package dev.welles.moviestick.ui

import dev.welles.moviestick.data.login.LoginFlow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.welles.moviestick.data.home.Place
import dev.welles.moviestick.data.stick.StickState

/** Choosing from Jellyfin (spec 3.2): only at home, logged in, with a stick. The catalog itself follows in step 6. */
@Composable
fun AddScreen(app: AppViewModel, place: Place, loggedIn: Boolean?, modifier: Modifier = Modifier) {
    val stick by app.stick.collectAsStateWithLifecycle()
    val login by containerViewModel { LoginViewModel(it) }.state.collectAsStateWithLifecycle()
    when {
        // The stored login is still being read (start).
        loggedIn == null -> Message(modifier, "")
        // One call site only: a second one would be a new screen whose reset wipes "Der Code ist abgelaufen." or an
        // error. A Quick Connect wait stays on screen also if one home check fails meanwhile; while it is not yet
        // known whether at home (just back in the foreground), the form stays, so nothing typed is lost.
        !loggedIn && (place != Place.Away || login is LoginFlow.State.QuickConnect) -> LoginScreen(modifier)
        place == Place.Away -> Message(modifier, "Nur zu Hause")
        place == Place.Unknown -> Message(modifier, "")
        stick == StickState.Reading -> Message(modifier, "")
        stick == StickState.NotChosen -> ChooseStick(app, modifier)
        stick == StickState.Missing -> Message(modifier, "Stick einstecken")
        stick == StickState.NotWritable -> Message(modifier, "Der Stick ist schreibgeschützt oder voll")
        stick == StickState.Unreadable -> Message(modifier, "Der Stick lässt sich nicht lesen")
        else -> Message(modifier, "Die Auswahl kommt mit dem nächsten Update.")
    }
}
