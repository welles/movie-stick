package dev.welles.moviestick.data

import dev.welles.moviestick.data.api.AndroidAppInfo
import dev.welles.moviestick.data.update.AppRelease
import dev.welles.moviestick.data.update.UpdateRules
import dev.welles.moviestick.data.update.UpdateState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateRulesTest {
    private fun release(version: Int) = AppRelease(AndroidAppInfo(version, "v$version", 1000, "abc"), "http://server/api/app/movie-stick.apk")

    @Test
    fun aCheckOffersOnlyNewerVersions() {
        assertEquals(UpdateState.UpToDate, UpdateRules.afterCheck(UpdateState.Idle, null, 5, false))
        assertEquals(UpdateState.UpToDate, UpdateRules.afterCheck(UpdateState.Idle, release(5), 5, false))
        assertEquals(UpdateState.Available(release(6)), UpdateRules.afterCheck(UpdateState.Idle, release(6), 5, false))
    }

    @Test
    fun aLoadedVersionStaysReadyOnlyIfItsFileIsThereAndStillCurrent() {
        val ready = UpdateState.Ready(release(6))
        assertSame(ready, UpdateRules.afterCheck(ready, release(6), 5, readyFileExists = true))
        assertEquals(UpdateState.Available(release(6)), UpdateRules.afterCheck(ready, release(6), 5, readyFileExists = false))
        // The server has a newer one meanwhile.
        assertEquals(UpdateState.Available(release(7)), UpdateRules.afterCheck(ready, release(7), 5, readyFileExists = true))
    }

    @Test
    fun aFailedCheckKeepsAKnownUpdateAndShowsErrorsOnlyWhenAsked() {
        val available = UpdateState.Available(release(6))
        assertSame(available, UpdateRules.afterFailedCheck(available, manual = true))
        assertTrue(UpdateRules.afterFailedCheck(UpdateState.Checking, manual = true) is UpdateState.Failed)
        assertEquals(UpdateState.Idle, UpdateRules.afterFailedCheck(UpdateState.Checking, manual = false))
        assertEquals(UpdateState.UpToDate, UpdateRules.afterFailedCheck(UpdateState.UpToDate, manual = false))
    }

    @Test
    fun theInstallGoesOnAfterThePermissionOnlyShortlyAfter() {
        val at = 1_000_000L
        assertEquals(6, UpdateRules.resumeVersion(6, at, at + 60_000))
        assertEquals(0, UpdateRules.resumeVersion(6, at, at + UpdateRules.RESUME_WITHIN_MS))
        assertEquals(0, UpdateRules.resumeVersion(6, 0, at))
        // A clock set back does not make an old marker count.
        assertEquals(0, UpdateRules.resumeVersion(6, at, at - 1))
        assertEquals(0, UpdateRules.resumeVersion(0, at, at))
    }

    @Test
    fun aLoadedUpdateWaitsForFilmsAndStickWork() {
        assertTrue(UpdateRules.installRightAway(playing = false, transferring = false, busy = false))
        assertFalse(UpdateRules.installRightAway(playing = true, transferring = false, busy = false))
        assertFalse(UpdateRules.installRightAway(playing = false, transferring = true, busy = false))
        assertFalse(UpdateRules.installRightAway(playing = false, transferring = false, busy = true))
    }
}
