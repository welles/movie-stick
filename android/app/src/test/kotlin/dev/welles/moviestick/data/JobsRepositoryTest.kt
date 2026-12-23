package dev.welles.moviestick.data

import dev.welles.moviestick.data.api.ApiException
import dev.welles.moviestick.data.api.JobInfo
import dev.welles.moviestick.data.jobs.JobsPorts
import dev.welles.moviestick.data.jobs.JobsRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class JobsRepositoryTest {
    private fun job(id: String, state: String = "queued") = JobInfo("j$id", id, id, "movie", "Film $id", state = state, bytes = 10)

    private class FakePorts : JobsPorts {
        override var online = true
        override var loggedIn = true
        val ownerFlow = MutableStateFlow<Any?>("a")
        override val owner: Any? get() = ownerFlow.value
        override val owners = ownerFlow
        var answer: suspend () -> List<JobInfo> = { emptyList() }
        override suspend fun jobs() = answer()
        val atServer = mutableListOf<String>()
        override suspend fun cancelAtServer(jobId: String) { atServer += "cancel $jobId" }
        override suspend fun retryAtServer(jobId: String) { atServer += "retry $jobId" }
        override var transferring = false
        var transferable = false
        override fun wouldTransfer(jobs: List<JobInfo>) = transferable
        val failed = mutableSetOf<String>()
        override fun failedHere(jobId: String) = jobId in failed
        val cancelledHere = mutableListOf<String>()
        override suspend fun cancelHere(job: JobInfo, cancelAtServer: suspend () -> Unit) {
            cancelledHere += job.id
            cancelAtServer()
        }
        val retriedHere = mutableListOf<String>()
        override fun retryHere(jobId: String) { retriedHere += jobId }
        var runs = 0
        override fun runNow() { runs++ }
    }

    private val ports = FakePorts()
    private var now = 1_000_000L

    private fun TestScope.repository() = JobsRepository(ports, backgroundScope, clock = { now })

    @Test
    fun anAnswerArrivingAfterAnAccountChangeIsDropped() = runTest(UnconfinedTestDispatcher()) {
        val repository = repository()
        ports.answer = { listOf(job("1")) }
        repository.refresh()
        assertEquals(listOf("j1"), repository.jobs.value.map { it.id })

        val gate = CompletableDeferred<Unit>()
        ports.answer = { gate.await(); listOf(job("old")) }
        val pending = launch { repository.refresh() }
        // Switched while the request runs: the late answer is dropped and the old list cleared.
        ports.ownerFlow.value = "b"
        runCurrent()
        gate.complete(Unit)
        pending.join()
        assertEquals(emptyList<JobInfo>(), repository.jobs.value)
    }

    @Test
    fun anAnswerArrivingAfterLogoutIsDropped() = runTest(UnconfinedTestDispatcher()) {
        val repository = repository()
        val gate = CompletableDeferred<Unit>()
        ports.answer = { gate.await(); listOf(job("1")) }
        val pending = launch { repository.refresh() }
        ports.loggedIn = false
        gate.complete(Unit)
        pending.join()
        assertTrue(repository.jobs.value.isEmpty())
    }

    @Test
    fun aFailureKeepsTheListAndAwayNothingIsAsked() = runTest(UnconfinedTestDispatcher()) {
        val repository = repository()
        ports.answer = { listOf(job("1")) }
        repository.refresh()
        ports.answer = { throw ApiException("unreachable", "weg") }
        repository.refresh()
        assertEquals(listOf("j1"), repository.jobs.value.map { it.id })

        ports.online = false
        ports.answer = { error("not asked away from home") }
        repository.refresh()
    }

    @Test
    fun readyFilesStartARunAtMostOnceAMinuteAndOnlyWithoutATransfer() = runTest(UnconfinedTestDispatcher()) {
        val repository = repository()
        ports.answer = { listOf(job("1", "ready")) }
        repository.refresh()
        assertEquals(0, ports.runs)

        ports.transferable = true
        ports.transferring = true
        repository.refresh()
        assertEquals(0, ports.runs)

        ports.transferring = false
        repository.refresh()
        assertEquals(1, ports.runs)
        now += 30_000
        repository.refresh()
        assertEquals(1, ports.runs)
        now += JobsRepository.KICK_INTERVAL
        repository.refresh()
        assertEquals(2, ports.runs)
    }

    @Test
    fun aTransferFailedHereIsRetriedHereAndOtherFailuresAtTheServer() = runTest(UnconfinedTestDispatcher()) {
        val repository = repository()
        ports.failed += "j1"
        repository.retry(job("1", "ready"))
        assertEquals(listOf("j1"), ports.retriedHere)
        assertTrue(ports.atServer.isEmpty())
        assertEquals(0, ports.runs)

        repository.retry(job("2", "failed"))
        assertEquals(listOf("retry j2"), ports.atServer)
        assertEquals(1, ports.runs)
    }

    @Test
    fun cancelGoesThroughTheRunnerToTheServer() = runTest(UnconfinedTestDispatcher()) {
        val repository = repository()
        repository.cancel(job("1"))
        assertEquals(listOf("j1"), ports.cancelledHere)
        assertEquals(listOf("cancel j1"), ports.atServer)
    }

    @Test
    fun aListFetchedForTheNewAccountStays() = runTest(UnconfinedTestDispatcher()) {
        val repository = repository()
        ports.answer = { listOf(job("old")) }
        repository.refresh()
        // The clearing after the change does not take the new account's list fetched right after it.
        ports.answer = { listOf(job("new")) }
        ports.ownerFlow.value = "b"
        repository.refresh()
        runCurrent()
        assertEquals(listOf("jnew"), repository.jobs.value.map { it.id })
    }
}
