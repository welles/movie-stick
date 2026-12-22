package dev.welles.moviestick.data.update

/** Decisions of the self-update that need no Android (spec 3.6). */
object UpdateRules {
    /** How long after opening the permission screen the install goes on by itself. */
    const val RESUME_WITHIN_MS = 10 * 60_000L

    /** The state after a successful check: [release] is the server's (null: it has none). A version already loaded
     *  and checked ([readyFileExists]) stays ready instead of being offered for download again. */
    fun afterCheck(previous: UpdateState, release: AppRelease?, installedVersion: Int, readyFileExists: Boolean): UpdateState {
        val ready = previous as? UpdateState.Ready
        return when {
            release == null || release.versionCode <= installedVersion -> UpdateState.UpToDate
            ready != null && ready.release.versionCode == release.versionCode && readyFileExists -> ready
            else -> UpdateState.Available(release)
        }
    }

    /** The state after a failed check: a known update stays; only a manual check without one shows the error. */
    fun afterFailedCheck(previous: UpdateState, manual: Boolean): UpdateState = when {
        previous.release != null -> previous
        manual -> UpdateState.Failed("Der Server ist nicht erreichbar.")
        // Not checked: shown as before (nothing, or "Aktuell" from an earlier check).
        previous == UpdateState.Checking -> UpdateState.Idle
        else -> previous
    }

    /** The version to install on return from the permission screen, 0 for none: only shortly after it was opened,
     *  so an update never installs itself days later without a tap. */
    fun resumeVersion(storedVersion: Int, storedAt: Long, now: Long): Int =
        if (storedVersion != 0 && now - storedAt in 0..<RESUME_WITHIN_MS) storedVersion else 0

    /** A loaded update installs right away only if that interrupts nothing (a film, a transfer, other stick work);
     *  else it waits for the next tap. */
    fun installRightAway(playing: Boolean, transferring: Boolean, busy: Boolean): Boolean = !playing && !transferring && !busy
}
