package dev.welles.moviestick.data.session

import dev.welles.moviestick.data.login.LoginStore
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Base64
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import dev.welles.moviestick.BuildConfig
import dev.welles.moviestick.data.api.ServerConnection
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/** The logged-in Jellyfin account of this installation. */
data class Account(val userId: String, val userName: String)

/** Device id, server address and login (spec 4.1). The device token is encrypted with a key in the Android
 *  Keystore; the device id stays for the life of the installation (also across logins), as the server keys the
 *  installation's state by it. */
class SessionStore(context: Context) : ServerConnection, LoginStore, dev.welles.moviestick.data.download.DownloadSession {
    private val prefs = context.getSharedPreferences("session", Context.MODE_PRIVATE)
    private val appContext = context.applicationContext
    private var keysetFailureCounted = false
    private val aeadLock = Any()
    private var aeadInstance: Aead? = null

    /** Opened once; a failed attempt is tried again on the next use. */
    private val aead: Aead get() = synchronized(aeadLock) { aeadInstance ?: openAead().also { aeadInstance = it } }

    private fun openAead(): Aead {
        AeadConfig.register()
        return try {
            buildAead().also { prefs.edit().remove(KEY_KEYSET_FAILURES).apply() }
        } catch (e: Exception) {
            // A key that is gone for good (lost or invalidated master key, e.g. after an OS update or Keystore reset)
            // fails on every start; a passing Keystore failure (busy after boot) does not. Only after three starts in
            // a row is the keyset wiped: the login it protected is gone anyway, and a new keyset lets logging in work
            // again. Counted per start, not per attempt; no guessing from exception types (also renamed by R8).
            if (!keysetFailureCounted) {
                keysetFailureCounted = true
                prefs.edit().putInt(KEY_KEYSET_FAILURES, prefs.getInt(KEY_KEYSET_FAILURES, 0) + 1).commit()
            }
            if (prefs.getInt(KEY_KEYSET_FAILURES, 0) < KEYSET_FAILURES_BEFORE_RESET) throw e
            freshAead()
        }
    }

    /** Wipes the keyset and the login it protected, and makes a new one. */
    private fun freshAead(): Aead {
        prefs.edit().remove(KEY_KEYSET_FAILURES).remove(KEY_TOKEN).remove(KEY_USER_ID).remove(KEY_USER_NAME).commit()
        appContext.getSharedPreferences(KEYSET_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        return buildAead()
    }

    private fun buildAead(): Aead = AndroidKeysetManager.Builder()
        .withSharedPref(appContext, "keyset", KEYSET_PREFS)
        .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
        .withMasterKeyUri("android-keystore://movie_stick_session")
        .build()
        .keysetHandle
        .getPrimitive(RegistryConfiguration.get(), Aead::class.java)

    override val deviceId: String = prefs.getString(KEY_DEVICE_ID, null) ?: UUID.randomUUID().toString().also {
        prefs.edit().putString(KEY_DEVICE_ID, it).apply()
    }

    /** Shown in Jellyfin's device list. */
    override val deviceName: String = Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
        ?.takeIf { it.isNotBlank() } ?: "${Build.MANUFACTURER} ${Build.MODEL}"

    private val _account = MutableStateFlow<Account?>(null)
    val account: StateFlow<Account?> = _account.asStateFlow()

    private val _loaded = MutableStateFlow(false)
    /** False until [load] has read the stored login; until then the app does not know whether it is logged in. */
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    /** Reads the stored login. Opens the Keystore (IPC, can be slow right after boot): call it off the main thread. */
    override fun load() = synchronized(this) {
        if (_loaded.value) return
        _account.value = readAccount()
        _loaded.value = true
    }

    private val _serverUrl = MutableStateFlow(prefs.getString(KEY_SERVER, null) ?: BuildConfig.DEFAULT_SERVER_URL)
    val serverUrlFlow: StateFlow<String> = _serverUrl.asStateFlow()

    override val baseUrl: String get() = _serverUrl.value
    override val appVersion: String = BuildConfig.VERSION_NAME

    @Volatile
    private var cachedToken: String? = null

    /** Only while [account] shows a login: after a passing Keystore failure at start the app counts as logged out,
     *  and then no request carries the token either. */
    override val token: String?
        get() = if (_account.value == null) null
        else cachedToken ?: prefs.getString(KEY_TOKEN, null)?.let { decrypt(it) }?.also { cachedToken = it }

    fun setServerUrl(url: String) {
        val clean = url.trim().trimEnd('/')
        prefs.edit().putString(KEY_SERVER, clean).apply()
        _serverUrl.value = clean
    }

    /** Throws if the Keystore cannot encrypt, also with a fresh keyset. */
    override fun saveLogin(token: String, account: Account) = synchronized(this) {
        val encrypted = try {
            encrypt(token)
        } catch (e: Exception) {
            // A new login replaces the stored one, so there is nothing left to protect: a fresh keyset lets it work
            // at once if the old key is gone for good (instead of only after more failing starts).
            synchronized(aeadLock) { aeadInstance = freshAead() }
            encrypt(token)
        }
        prefs.edit()
            .putString(KEY_TOKEN, encrypted)
            .putString(KEY_USER_ID, account.userId)
            .putString(KEY_USER_NAME, account.userName)
            .apply()
        cachedToken = token
        _account.value = account
    }

    fun clearLogin() = synchronized(this) {
        prefs.edit().remove(KEY_TOKEN).remove(KEY_USER_ID).remove(KEY_USER_NAME).apply()
        cachedToken = null
        _account.value = null
    }

    /** The stored login, if its token can still be read: a lost or invalidated Keystore key (some devices, OS updates)
     *  makes it unreadable, and then the app counts as logged out instead of showing an account it cannot use. */
    private fun readAccount(): Account? {
        val id = prefs.getString(KEY_USER_ID, null) ?: return null
        val name = prefs.getString(KEY_USER_NAME, null) ?: return null
        val stored = prefs.getString(KEY_TOKEN, null) ?: return null
        when (val result = decryptResult(stored)) {
            is Decrypted.Ok -> cachedToken = result.value
            Decrypted.Invalid -> {
                prefs.edit().remove(KEY_TOKEN).remove(KEY_USER_ID).remove(KEY_USER_NAME).apply()
                return null
            }
            // Not logged in for this run, but nothing erased.
            Decrypted.Unavailable -> return null
        }
        return Account(id, name)
    }

    private fun encrypt(value: String): String =
        Base64.encodeToString(aead.encrypt(value.toByteArray(), deviceId.toByteArray()), Base64.NO_WRAP)

    private sealed interface Decrypted {
        data class Ok(val value: String) : Decrypted
        /** The key no longer fits the token (lost or invalidated key): the login is gone for good. */
        data object Invalid : Decrypted
        /** The Keystore or keyset could not be opened this time; maybe it works on the next start. */
        data object Unavailable : Decrypted
    }

    private fun decryptResult(value: String): Decrypted {
        val primitive = try {
            aead
        } catch (e: Exception) {
            return Decrypted.Unavailable
        }
        return try {
            Decrypted.Ok(String(primitive.decrypt(Base64.decode(value, Base64.NO_WRAP), deviceId.toByteArray())))
        } catch (e: java.security.GeneralSecurityException) {
            Decrypted.Invalid
        } catch (e: Exception) {
            Decrypted.Unavailable
        }
    }

    private fun decrypt(value: String): String? = (decryptResult(value) as? Decrypted.Ok)?.value

    private companion object {
        const val KEYSET_PREFS = "session_keys"
        const val KEY_KEYSET_FAILURES = "keyset_failures"
        const val KEYSET_FAILURES_BEFORE_RESET = 3
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_SERVER = "server_url"
        const val KEY_TOKEN = "token"
        const val KEY_USER_ID = "user_id"
        const val KEY_USER_NAME = "user_name"
    }
}
