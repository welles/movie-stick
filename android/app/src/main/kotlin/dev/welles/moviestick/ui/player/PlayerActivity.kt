package dev.welles.moviestick.ui.player

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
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

/** The player (spec 6.2, 6.4): full screen, landscape, the screen stays on. */
class PlayerActivity : ComponentActivity() {
    private var playback: Playback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as MovieStickApp).container
        // Restarted by the system (rare: size changes do not restart it): the title that played last.
        val itemId = savedInstanceState?.getString(EXTRA_ITEM) ?: intent.getStringExtra(EXTRA_ITEM)
        val title = (container.stick.state.value as? StickState.Ready)?.content?.titles?.firstOrNull { it.id == itemId }
        if (title == null) {
            Toast.makeText(this, "Der Titel ist nicht auf dem Stick.", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        val playback = Playback(this, container, lifecycleScope).also { playback = it }
        playback.start(title, fromStart = savedInstanceState == null && intent.getBooleanExtra(EXTRA_FROM_START, false))
        setContent {
            MovieStickTheme { PlayerScreen(playback, onClose = ::finish) }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        playback?.title?.let { outState.putString(EXTRA_ITEM, it.id) }
    }

    override fun onStop() {
        super.onStop()
        playback?.let {
            it.player.pause()
            it.close()
        }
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
