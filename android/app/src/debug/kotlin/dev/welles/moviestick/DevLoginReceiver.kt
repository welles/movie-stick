package dev.welles.moviestick

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.welles.moviestick.data.session.Account

/** Debug builds only: stores a device token made by hand on a local dev server, for tests in the emulator.
 *  `adb shell am broadcast -a dev.welles.moviestick.DEV_LOGIN -n dev.welles.moviestick/.DevLoginReceiver
 *  --es server http://10.0.2.2:5230 --es token … --es userId … --es userName …` */
class DevLoginReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val container = (context.applicationContext as MovieStickApp).container
        val pending = goAsync()
        Thread {
            try {
                container.session.load()
                intent.getStringExtra("server")?.let { container.session.setServerUrl(it) }
                container.session.saveLogin(
                    intent.getStringExtra("token") ?: return@Thread,
                    Account(intent.getStringExtra("userId") ?: "", intent.getStringExtra("userName") ?: "dev"),
                )
                container.home.check()
            } finally {
                pending.finish()
            }
        }.start()
    }
}
