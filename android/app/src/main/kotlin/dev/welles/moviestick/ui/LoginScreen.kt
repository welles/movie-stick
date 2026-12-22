package dev.welles.moviestick.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** Login with the Jellyfin account (spec 3.1): password, or a Quick Connect code to confirm in another Jellyfin app. */
@Composable
fun LoginScreen(modifier: Modifier = Modifier, onCancel: (() -> Unit)? = null) {
    val login = containerViewModel { LoginViewModel(it) }
    LaunchedEffect(Unit) { login.reset() }
    // Leaving on purpose (back, Abbrechen, another tab) ends a Quick Connect wait, so a code confirmed later does
    // not log in; rotating the device or a short "away" does not (the ViewModel keeps waiting).
    val cancel = onCancel?.let { { login.cancelQuickConnect(); it() } }
    if (cancel != null) BackHandler(onBack = cancel)
    val state by login.state.collectAsStateWithLifecycle()
    var username by rememberSaveable { mutableStateOf("") }
    // Not saveable: the saved state lives outside the app; losing the password on rotation is fine.
    var password by remember { mutableStateOf("") }

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = 480.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("Mit Jellyfin anmelden", style = MaterialTheme.typography.headlineSmall)
            when (val current = state) {
                is LoginViewModel.State.QuickConnect -> {
                    Text("Code in Jellyfin bestätigen", style = MaterialTheme.typography.titleMedium)
                    Text(
                        current.code.chunked(3).joinToString(" "),
                        fontSize = 56.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.align(Alignment.CenterHorizontally),
                    )
                    CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
                    TextButton(onClick = login::cancelQuickConnect, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("Abbrechen") }
                }
                else -> {
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text("Benutzername") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("Passwort") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { login.loginWithPassword(username, password) }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    val busy = current == LoginViewModel.State.Busy
                    Button(
                        onClick = { login.loginWithPassword(username, password) },
                        enabled = !busy && username.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Anmelden") }
                    HorizontalDivider()
                    OutlinedButton(onClick = login::startQuickConnect, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Text("Mit Quick Connect anmelden")
                    }
                    if (cancel != null) TextButton(onClick = cancel, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("Abbrechen") }
                    when (current) {
                        is LoginViewModel.State.Failed -> Text(current.message, color = MaterialTheme.colorScheme.error)
                        LoginViewModel.State.QuickConnectExpired -> Text("Der Code ist abgelaufen.", color = MaterialTheme.colorScheme.error)
                        LoginViewModel.State.Busy -> CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
                        else -> Unit
                    }
                }
            }
        }
    }
}
