package dev.welles.moviestick.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.welles.moviestick.data.home.Place

enum class Tab(val label: String) { Stick("Auf dem Stick"), Add("Hinzufügen"), Settings("Einstellungen") }

/** The three tabs (spec 6.2); a bar at the bottom on phones, a rail at the side on tablets. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppShell() {
    val app = containerViewModel { AppViewModel(it) }
    val place by app.place.collectAsStateWithLifecycle()
    val account by app.account.collectAsStateWithLifecycle()
    val accountLoaded by app.accountLoaded.collectAsStateWithLifecycle()
    val login = containerViewModel { LoginViewModel(it) }
    var tab by rememberSaveable { mutableStateOf(Tab.Stick) }
    val snackbar = androidx.compose.runtime.remember { androidx.compose.material3.SnackbarHostState() }
    LaunchedEffect(app) { app.messages.collect { snackbar.showSnackbar(it) } }

    // Also when the app gets home: started away, the check could not reach the server.
    LaunchedEffect(account, place == Place.Home) { if (place == Place.Home) app.checkSession() }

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
                        Icon(
                            when (entry) {
                                Tab.Stick -> Icons.Default.Usb
                                Tab.Add -> Icons.Default.Add
                                Tab.Settings -> Icons.Default.Settings
                            },
                            contentDescription = null,
                        )
                    },
                    label = { Text(entry.label) },
                )
            }
        },
    ) {
        Scaffold(
            snackbarHost = { androidx.compose.material3.SnackbarHost(snackbar) },
            topBar = {
                TopAppBar(
                    title = { Text(tab.label) },
                    actions = { PlaceBadge(place, Modifier.padding(end = 16.dp)) },
                )
            },
        ) { padding ->
            val modifier = Modifier.padding(padding)
            when (tab) {
                Tab.Stick -> StickScreen(app, modifier)
                Tab.Add -> AddScreen(app, place, if (accountLoaded) account != null else null, modifier)
                Tab.Settings -> SettingsScreen(app, modifier)
            }
        }
    }
}

/** "Zu Hause" or "Unterwegs", without a switch: the app finds out itself (spec 6.1). */
@Composable
fun PlaceBadge(place: Place, modifier: Modifier = Modifier) {
    if (place == Place.Unknown) return
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(
            if (place == Place.Home) Icons.Default.Home else Icons.Default.CloudOff,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            if (place == Place.Home) "Zu Hause" else "Unterwegs",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
