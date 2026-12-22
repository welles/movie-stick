package dev.welles.moviestick.data.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.provider.Settings
import android.util.Log
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import dev.welles.moviestick.MovieStickApp
import dev.welles.moviestick.data.api.AndroidAppInfo
import dev.welles.moviestick.data.api.ServerApi
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** An app version the server offers, with where to load it. */
data class AppRelease(val info: AndroidAppInfo, val apkUrl: String) {
    val versionCode: Int get() = info.versionCode
}

/** Where the self-update stands (spec 3.6). */
sealed interface UpdateState {
    /** Debug build, or not checked yet. */
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class Available(val release: AppRelease) : UpdateState
    /** Sent to "Unbekannte Apps installieren"; goes on by itself when back with the permission. */
    data class NeedsPermission(val release: AppRelease) : UpdateState
    data class Downloading(val release: AppRelease, val progress: Float?) : UpdateState
    /** Loaded and checked; installs on "Aktualisieren" (not while a transfer runs or a title plays). */
    data class Ready(val release: AppRelease) : UpdateState
    data class Installing(val release: AppRelease) : UpdateState
    data class Failed(val message: String, val release: AppRelease? = null) : UpdateState
}

val UpdateState.release: AppRelease?
    get() = when (this) {
        is UpdateState.Available -> release
        is UpdateState.NeedsPermission -> release
        is UpdateState.Downloading -> release
        is UpdateState.Ready -> release
        is UpdateState.Installing -> release
        is UpdateState.Failed -> release
        else -> null
    }

/**
 * Self-update from the server (spec 3.6, like notes-app's): the image brings along the APK of its own commit
 * (`/api/app`), so an update appears once the server runs a newer commit. Loads it, checks size, SHA-256 and package
 * name, and hands it to [PackageInstaller]. Android checks the signature (same key as installed) and asks for
 * confirmation unless the app installed the current version itself. Only release builds update themselves ([enabled]).
 */
class AppUpdater(
    private val context: Context,
    private val baseUrl: () -> String,
    private val versionCode: Int,
    private val enabled: Boolean,
    /** A transfer to the stick runs: installing would kill it (spec 3.6: "Nach der Übertragung"). */
    private val transferring: () -> Boolean,
    /** A title plays: a finished download waits for "Aktualisieren" instead of ending the film. */
    private val playing: () -> Boolean,
    /** The app works on the stick (a download run, also one waiting for files, or a deletion): a finished download
     *  then waits for "Aktualisieren" instead of interrupting it. */
    private val busy: () -> Boolean = { false },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = HttpClient(io.ktor.client.engine.okhttp.OkHttp) {
        expectSuccess = false
        // A redirect (captive portal) must fail, not load its page as the APK.
        followRedirects = false
        install(HttpTimeout) { connectTimeoutMillis = 10_000; socketTimeoutMillis = 60_000 }
    }
    private val dir = File(context.cacheDir, "updates")
    private val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private var job: Job? = null
    @Volatile private var jobIsCheck = false
    @Volatile private var lastCheck = 0L
    /** Version to install right after the next successful check (permission granted, process restarted meanwhile). */
    @Volatile private var resumeVersion: Int? = null
    @Volatile private var sessionId: Int? = null
    @Volatile private var confirmation: Intent? = null
    @Volatile private var confirmationMissed = false
    @Volatile private var committedAt = 0L
    @Volatile private var readyFile: File? = null

    init {
        // APKs and installer sessions of earlier processes. A recently committed session stays: its confirmation may
        // still be on screen while this process was restarted.
        if (enabled) scope.launch {
            dir.listFiles()?.forEach { it.delete() }
            val installer = context.packageManager.packageInstaller
            val committed = prefs.getInt(KEY_SESSION, -1).takeIf {
                System.currentTimeMillis() - prefs.getLong(KEY_SESSION_AT, 0) < KEEP_COMMITTED_MS
            }
            installer.mySessions
                .filter { it.sessionId != sessionId && it.sessionId != committed }
                .forEach { runCatching { installer.abandonSession(it.sessionId) } }
        }
    }

    /** "Nach Updates suchen" in the settings. */
    @Synchronized
    fun check() {
        if (enabled) launch(check = true) { checkNow(manual = true) }
    }

    /** Back in the foreground at home: checks at most every few minutes, goes on after the permission screen, shows
     *  a confirmation that could not be shown in the background. */
    // Synchronized, like the other entry points: called from the main thread and from the container's collector.
    @Synchronized
    fun checkIfDue() {
        if (!enabled) return
        val s = _state.value
        if (s is UpdateState.Installing) {
            val pending = confirmation ?: return
            if (!confirmationMissed) return
            confirmationMissed = false
            showConfirmation(pending)
            return
        }
        if (s is UpdateState.Downloading || s is UpdateState.Ready) return
        // Only right after the permission screen: days later an update must not install itself without a tap.
        val pendingVersion = prefs.getInt(KEY_AFTER_PERMISSION, 0)
            .takeIf { System.currentTimeMillis() - prefs.getLong(KEY_AFTER_PERMISSION_AT, 0) < RESUME_WITHIN_MS } ?: 0
        if (pendingVersion == 0) prefs.edit { remove(KEY_AFTER_PERMISSION) }
        if (pendingVersion != 0) {
            prefs.edit { remove(KEY_AFTER_PERMISSION) }
            if (canInstall()) {
                if (s is UpdateState.NeedsPermission && s.release.versionCode == pendingVersion) return install()
                // New process (Android restarts the app when the permission changes): on once the release is known.
                resumeVersion = pendingVersion
                return launch(check = true) { checkNow(manual = false) }
            }
            // Back without the permission: the update stays offered.
            if (s is UpdateState.NeedsPermission) _state.value = UpdateState.Available(s.release)
        }
        if (System.currentTimeMillis() - lastCheck >= CHECK_INTERVAL_MS) launch(check = true) { checkNow(manual = false) }
    }

    /** "Aktualisieren": loads (if not yet), then installs. Not while a transfer to the stick runs. */
    @Synchronized
    fun install() {
        if (!enabled) return
        if (_state.value is UpdateState.Installing) return resumeInstallation()
        val release = _state.value.release ?: return
        if (transferring()) {
            // Back from the permission screen with a transfer running: offered again, "Nach der Übertragung".
            if (_state.value is UpdateState.NeedsPermission) _state.value = UpdateState.Available(release)
            return
        }
        downloadedApk(release)?.let { return installDownloaded(release, it) }
        // A running automatic check must not swallow the tap.
        if (job?.isActive == true) { if (jobIsCheck) job?.cancel() else return }
        if (!canInstall()) {
            val opened = runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri())
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.isSuccess
            if (opened) prefs.edit { putInt(KEY_AFTER_PERMISSION, release.versionCode); putLong(KEY_AFTER_PERMISSION_AT, System.currentTimeMillis()) }
            _state.value = if (opened) UpdateState.NeedsPermission(release)
            else UpdateState.Failed("Installation unbekannter Apps ist nicht erlaubt.", release)
            return
        }
        prefs.edit { remove(KEY_AFTER_PERMISSION) }
        launch {
            // The offer may be old (server updated since, app kept open): the APK there now is checked against what
            // the server says now. Not reachable: tried with the known one, which fails or works by itself.
            val current = try {
                latest()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                release
            }
            if (current == null || current.versionCode <= versionCode) {
                _state.value = UpdateState.UpToDate
                return@launch
            }
            val release = current
            val file = try {
                download(release)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Update download failed", e)
                _state.value = UpdateState.Failed(e.message ?: e.toString(), release)
                return@launch
            }
            readyFile = file
            _state.value = UpdateState.Ready(release)
            // Right on, unless that would end a film or a transfer started meanwhile: then on the next tap.
            if (!playing() && !transferring() && !busy()) {
                job = null
                installDownloaded(release, file)
            }
        }
    }

    @Synchronized
    private fun installDownloaded(release: AppRelease, file: File) {
        if (job?.isActive == true && jobIsCheck) job?.cancel()
        _state.value = UpdateState.Installing(release)
        jobIsCheck = false
        job = scope.launch {
            try {
                commit(file)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Update install failed", e)
                _state.value = UpdateState.Failed(e.message ?: e.toString(), release)
            }
        }
    }

    private fun downloadedApk(release: AppRelease): File? =
        readyFile?.takeIf { it.name == apkName(release) && it.exists() }

    private fun notInstalled(release: AppRelease): UpdateState =
        if (downloadedApk(release) != null) UpdateState.Ready(release) else UpdateState.Available(release)

    private fun forgetSession() {
        sessionId = null
        prefs.edit { remove(KEY_SESSION); remove(KEY_SESSION_AT) }
    }

    /** A second tap while installing: shows the confirmation again, or gives up a session that never asked for one. */
    @Synchronized
    private fun resumeInstallation() {
        val release = (_state.value as? UpdateState.Installing)?.release ?: return
        confirmation?.let { showConfirmation(it); return }
        if (job?.isActive == true) return
        val installer = context.packageManager.packageInstaller
        val id = sessionId
        if (id != null && installer.getSessionInfo(id) != null) {
            // May still be installing without a confirmation (slow devices).
            if (System.currentTimeMillis() - committedAt < STUCK_AFTER_MS) return
            runCatching { installer.abandonSession(id) }
        }
        forgetSession()
        _state.value = notInstalled(release)
    }

    internal fun onConfirmationNeeded(session: Int, intent: Intent) {
        if (session != sessionId) return
        confirmation = intent
        val foreground = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        confirmationMissed = !foreground || !showConfirmation(intent)
    }

    private fun showConfirmation(intent: Intent): Boolean =
        runCatching { context.startActivity(Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { Log.w(TAG, "Confirmation not shown", it) }
            .isSuccess

    internal fun onInstallResult(session: Int, status: Int, message: String?) {
        if (session != sessionId) return
        forgetSession()
        confirmation = null
        confirmationMissed = false
        val release = (_state.value as? UpdateState.Installing)?.release ?: return
        _state.value = when (status) {
            PackageInstaller.STATUS_SUCCESS -> UpdateState.UpToDate
            PackageInstaller.STATUS_FAILURE_ABORTED -> notInstalled(release)
            PackageInstaller.STATUS_FAILURE_CONFLICT -> UpdateState.Failed("Die Signatur passt nicht zur installierten App.", release)
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> UpdateState.Failed(message ?: "Nicht kompatibel mit diesem Gerät.", release)
            else -> UpdateState.Failed(message ?: "Installation fehlgeschlagen ($status).", release)
        }
    }

    @Synchronized
    private fun launch(check: Boolean = false, block: suspend () -> Unit) {
        if (job?.isActive == true) return
        jobIsCheck = check
        job = scope.launch { block() }
    }

    private fun canInstall() = context.packageManager.canRequestPackageInstalls()

    /** Only a successful check counts for the interval; away, the next return home tries again. */
    private suspend fun checkNow(manual: Boolean) {
        val previous = _state.value
        // An automatic check keeps a known update visible while it runs.
        if (manual || previous.release == null) _state.value = UpdateState.Checking
        val started = _state.value
        var succeeded = false
        val result = try {
            val release = latest()
            lastCheck = System.currentTimeMillis()
            succeeded = true
            val ready = previous as? UpdateState.Ready
            when {
                release == null || release.versionCode <= versionCode -> UpdateState.UpToDate
                ready != null && ready.release.versionCode == release.versionCode && readyFile?.exists() == true -> ready
                else -> UpdateState.Available(release)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.i(TAG, "Update check failed", e)
            // An install waiting for this check (after the permission) is not done hours later by surprise.
            resumeVersion = null
            when {
                previous.release != null -> previous
                manual -> UpdateState.Failed("Der Server ist nicht erreichbar.")
                // Not checked: shown as before (nothing, or "Aktuell" from an earlier check).
                previous == UpdateState.Checking -> UpdateState.Idle
                else -> previous
            }
        }
        currentCoroutineContext().ensureActive()
        if (!_state.compareAndSet(started, result)) return
        if (succeeded) resumeAfterPermission()
    }

    /** The server's app, null if it has none (404). */
    private suspend fun latest(): AppRelease? {
        val base = baseUrl().trimEnd('/')
        val response = http.get("$base/api/app")
        if (response.status.value == 404) return null
        if (!response.status.isSuccess()) error("HTTP ${response.status.value}")
        val info = ServerApi.JsonFormat.decodeFromString<AndroidAppInfo>(response.bodyAsText())
        return AppRelease(info, "$base/api/app/$APK_NAME")
    }

    private fun resumeAfterPermission() {
        val version = resumeVersion ?: return
        resumeVersion = null
        val s = _state.value
        if (s is UpdateState.Available && s.release.versionCode == version && canInstall()) {
            job = null
            install()
        }
    }

    private suspend fun download(release: AppRelease): File {
        dir.mkdirs()
        val file = File(dir, apkName(release))
        val digest = MessageDigest.getInstance("SHA-256")
        _state.value = UpdateState.Downloading(release, null)
        http.prepareGet(release.apkUrl).execute { response ->
            if (!response.status.isSuccess()) error("Download: HTTP ${response.status.value}")
            val total = response.contentLength() ?: release.info.size.takeIf { it > 0 }
            val channel = response.bodyAsChannel()
            file.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                var done = 0L
                var shownPercent = -1
                while (true) {
                    val n = channel.readAvailable(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    digest.update(buffer, 0, n)
                    done += n
                    if (total != null) {
                        val percent = (done * 100 / total).toInt()
                        if (percent != shownPercent) {
                            shownPercent = percent
                            _state.value = UpdateState.Downloading(release, (done.toFloat() / total).coerceAtMost(1f))
                        }
                    }
                }
            }
        }
        try {
            if (file.length() != release.info.size) error("Download unvollständig.")
            val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
            if (!sha256.equals(release.info.sha256, ignoreCase = true)) error("Prüfsumme stimmt nicht.")
            val archive = context.packageManager.getPackageArchiveInfo(file.path, 0)
            if (archive?.packageName != context.packageName) error("Keine Movie-Stick-APK.")
        } catch (e: Exception) {
            file.delete()
            throw e
        }
        return file
    }

    private fun commit(file: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(file.length())
            // Without asking when this app installed the current version (Android 12+).
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) setPackageSource(PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE)
        }
        val id = installer.createSession(params)
        sessionId = id
        confirmation = null
        try {
            installer.openSession(id).use { session ->
                session.openWrite(APK_NAME, 0, file.length()).use { out ->
                    file.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                val intent = Intent(context, InstallResultReceiver::class.java).setPackage(context.packageName)
                // Mutable: the installer adds status and confirmation as extras.
                val pending = PendingIntent.getBroadcast(context, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                session.commit(pending.intentSender)
                committedAt = System.currentTimeMillis()
                prefs.edit { putInt(KEY_SESSION, id); putLong(KEY_SESSION_AT, committedAt) }
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(id) }
            forgetSession()
            throw e
        }
    }

    private fun apkName(release: AppRelease) = "movie-stick-${release.versionCode}.apk"

    private companion object {
        const val TAG = "AppUpdate"
        const val APK_NAME = "movie-stick.apk"
        const val KEY_AFTER_PERMISSION = "installAfterPermission"
        const val KEY_AFTER_PERMISSION_AT = "installAfterPermissionAt"
        /** How long after opening the permission screen the install goes on by itself. */
        const val RESUME_WITHIN_MS = 10 * 60_000L
        const val KEY_SESSION = "committedSession"
        const val KEY_SESSION_AT = "committedSessionAt"
        const val KEEP_COMMITTED_MS = 60 * 60 * 1000L
        /** Automatic checks on coming to the foreground at home, at most this often (spec 3.6). */
        const val CHECK_INTERVAL_MS = 5 * 60 * 1000L
        const val STUCK_AFTER_MS = 2 * 60_000L
    }
}

/** Status of the installation session: shows the system confirmation, reports the result to the updater. Declared
 *  in the manifest under this name, which must never change (the installer reports to it across the update). */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val updater = (context.applicationContext as? MovieStickApp)?.container?.updater ?: return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val session = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirm = androidx.core.content.IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
            if (confirm != null) updater.onConfirmationNeeded(session, confirm)
            return
        }
        updater.onInstallResult(session, status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
    }
}
