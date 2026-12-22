package dev.welles.moviestick

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner

class MovieStickApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        dev.welles.moviestick.data.download.DownloadWorker.createChannel(this)
        // The stick is read in onStart below, right after this.
        // At home or away is checked only while the app is in the foreground (spec 6.1).
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                container.home.start(this@MovieStickApp)
                container.stick.refresh()
                if (container.home.place.value == dev.welles.moviestick.data.home.Place.Home) container.updater.checkIfDue()
            }

            override fun onStop(owner: LifecycleOwner) = container.home.stop(this@MovieStickApp)
        })
    }
}
