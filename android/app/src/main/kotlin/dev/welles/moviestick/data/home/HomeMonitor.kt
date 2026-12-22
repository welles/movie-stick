package dev.welles.moviestick.data.home

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** At home or away (spec 6.1). Unknown until the first check. */
enum class Place { Unknown, Home, Away }

/** At home means: the server answers. Checked on start, on every network change and every minute while the app is
 *  in the foreground ([start]/[stop]). */
class HomeMonitor(
    private val scope: CoroutineScope,
    private val isServerReachable: suspend () -> Boolean,
    private val intervalMillis: Long = 60_000,
) {
    private val _place = MutableStateFlow(Place.Unknown)
    val place: StateFlow<Place> = _place.asStateFlow()

    private val checking = Mutex()
    private var ticker: Job? = null
    private var callback: ConnectivityManager.NetworkCallback? = null

    private val again = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Checks now. A request while a check runs is not dropped: that check may answer for the situation before the
     *  event (e.g. the old network), so one more follows it. */
    fun check() {
        scope.launch {
            if (!checking.tryLock()) {
                again.set(true)
                return@launch
            }
            try {
                do {
                    again.set(false)
                    _place.value = if (isServerReachable()) Place.Home else Place.Away
                } while (again.get())
            } finally {
                checking.unlock()
            }
            // Asked for between the last check and the unlock.
            if (again.get()) check()
        }
    }

    /** Foreground: watch the network and check every minute. */
    fun start(context: Context) {
        if (ticker != null) return
        // Back in the foreground the device may be somewhere else: unknown until the first check.
        _place.value = Place.Unknown
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = check()
            override fun onLost(network: Network) = check()
        }.also { connectivity.registerDefaultNetworkCallback(it) }
        ticker = scope.launch {
            while (true) {
                check()
                delay(intervalMillis)
            }
        }
    }

    fun stop(context: Context) {
        ticker?.cancel()
        ticker = null
        callback?.let { context.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) }
        callback = null
    }

    /** For tests and after a login: wait for a fresh answer. */
    suspend fun checkNow(): Place = checking.withLock {
        (if (isServerReachable()) Place.Home else Place.Away).also { _place.value = it }
    }
}
