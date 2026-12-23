package dev.welles.moviestick.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.welles.moviestick.data.home.Place
import dev.welles.moviestick.data.jobs.JobLines
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** The tabs (spec 6.2): what is on the stick, the jobs, choosing, settings. [title] heads the page. */
enum class Tab(val label: String, val title: String) {
    Stick("Ansehen", "Auf dem Stick"),
    Jobs("Aufträge", "Aufträge"),
    Add("Hinzufügen", "Hinzufügen"),
    Settings("Einstellungen", "Einstellungen"),
}

/** A bar at the bottom on phones, a rail at the side on tablets. The jobs are asked here, whichever tab shows, for
 *  the "Aufträge" badge and the status bar. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppShell() {
    val app = containerViewModel { AppViewModel(it) }
    val jobsVm = containerViewModel { JobsViewModel(it) }
    val place by app.place.collectAsStateWithLifecycle()
    val account by app.account.collectAsStateWithLifecycle()
    val accountLoaded by app.accountLoaded.collectAsStateWithLifecycle()
    val jobs by jobsVm.jobs.collectAsStateWithLifecycle()
    val downloads by jobsVm.downloads.collectAsStateWithLifecycle()
    val login = containerViewModel { LoginViewModel(it) }
    var tab by rememberSaveable { mutableStateOf(Tab.Stick) }
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(app) { app.messages.collect { snackbar.showSnackbar(it) } }

    // Also when the app gets home: started away, the check could not reach the server.
    LaunchedEffect(account, place == Place.Home) { if (place == Place.Home) app.checkSession() }

    // Away the list is the last one from home: no badge, ring or bar from it (it shows again at home).
    val atHome = place == Place.Home
    val current = if (atHome) JobLines.current(jobs, downloads) else null
    val pending = if (atHome) JobLines.pending(jobs, downloads) else 0
    // The jobs while the app is in the foreground at home and logged in: often while something moves, else seldom
    // (a job chosen on another device of the account shows up).
    val busy = pending > 0 || downloads.transfer != null
    val busyNow by rememberUpdatedState(busy)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, place == Place.Home, account?.userId) {
        if (place != Place.Home || account == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                jobsVm.refresh()
                // The pace after this answer; a job chosen meanwhile (something starts to move) ends the long wait.
                val was = busyNow
                withTimeoutOrNull(if (was) 3_000L else 20_000L) { snapshotFlow { busyNow }.first { it && !was } }
            }
        }
    }

    NavigationSuiteScaffold(
        navigationSuiteItems = {
            Tab.entries.forEach { entry ->
                item(
                    selected = tab == entry,
                    onClick = {
                        // Another tab leaves a running login on purpose.
                        if (entry != tab) login.cancel()
                        tab = entry
                    },
                    icon = {
                        when (entry) {
                            Tab.Stick -> Icon(Icons.Default.PlayCircle, contentDescription = null)
                            Tab.Jobs -> JobsIcon(current?.fraction, active = pending > 0)
                            Tab.Add -> Icon(Icons.Default.Add, contentDescription = null)
                            Tab.Settings -> Icon(Icons.Default.Settings, contentDescription = null)
                        }
                    },
                    label = { Text(entry.label) },
                    badge = if (entry == Tab.Jobs && pending > 0) {
                        { Badge(containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary) { Text("$pending") } }
                    } else null,
                )
            }
        },
    ) {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbar) },
            topBar = {
                TopAppBar(
                    title = { Text(tab.title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold) },
                    actions = { PlaceBadge(place, Modifier.padding(end = 16.dp)) },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                )
            },
        ) { padding ->
            Column(Modifier.padding(padding).fillMaxSize()) {
                val modifier = Modifier.weight(1f)
                when (tab) {
                    Tab.Stick -> StickScreen(app, modifier)
                    Tab.Jobs -> when {
                        accountLoaded && account == null -> Message(modifier, "Erst unter „Hinzufügen“ anmelden")
                        place == Place.Away -> Message(modifier, "Aufträge sieht man nur zu Hause")
                        else -> JobsScreen(jobsVm, modifier)
                    }
                    Tab.Add -> AddScreen(app, place, if (accountLoaded) account != null else null, modifier)
                    Tab.Settings -> SettingsScreen(app, modifier)
                }
                // "Läuft gerade" under the stick and the catalog (not on the jobs page itself, not away).
                if (current != null && place == Place.Home && (tab == Tab.Stick || tab == Tab.Add)) {
                    JobsStatusBar(
                        current,
                        pending,
                        jobsVm::poster,
                        jobsVm.token,
                        onOpen = { tab = Tab.Jobs },
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                    )
                }
            }
        }
    }
}

/** "Zu Hause" or "Unterwegs", without a switch: the app finds out itself (spec 6.1). */
@Composable
fun PlaceBadge(place: Place, modifier: Modifier = Modifier) {
    if (place == Place.Unknown) return
    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = modifier) {
        Row(
            Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (place == Place.Home) {
                Box(Modifier.size(10.dp).background(HomeGreen, CircleShape))
            } else {
                Icon(Icons.Default.CloudOff, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(
                if (place == Place.Home) "Zu Hause" else "Unterwegs",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private val HomeGreen = Color(0xFF6FCF7F)
