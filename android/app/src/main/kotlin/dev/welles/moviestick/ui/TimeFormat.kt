package dev.welles.moviestick.ui

import java.util.Locale

/** "0:42:10": hours always shown, as in "Fortsetzen ab 0:42:10" (spec 3.3). */
fun clock(seconds: Long): String {
    val s = seconds.coerceAtLeast(0)
    return String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s % 3600 / 60, s % 60)
}
