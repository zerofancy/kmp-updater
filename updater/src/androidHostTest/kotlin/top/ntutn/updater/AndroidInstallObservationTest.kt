package top.ntutn.updater

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidInstallObservationTest {
    @Test fun emptyAndTerminalRecordsWaitForChangesInsteadOfPolling() = runTest {
        val changes = MutableStateFlow(0L)
        var snapshot: AndroidInstallSessionStatus? = null
        var reads = 0
        val received = mutableListOf<AndroidInstallSessionStatus?>()
        backgroundScope.launch {
            installStatusUpdates(changes) { reads++; snapshot }.collect { received += it }
        }
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(1, reads)
        assertEquals(listOf<AndroidInstallSessionStatus?>(null), received)

        snapshot = status(AndroidInstallSessionState.Succeeded)
        changes.value++
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(2, reads)
        assertEquals(snapshot, received.last())

        snapshot = snapshot.copy(acknowledged = true)
        changes.value++
        runCurrent()
        assertEquals(3, reads)
        assertEquals(true, received.last()?.acknowledged)
    }

    @Test fun newSubmissionWakesIdleObserverAndTerminalResultStopsPolling() = runTest {
        val changes = MutableStateFlow(0L)
        var snapshot: AndroidInstallSessionStatus? = null
        var reads = 0
        val received = mutableListOf<AndroidInstallSessionStatus?>()
        backgroundScope.launch {
            installStatusUpdates(changes) { reads++; snapshot }.collect { received += it }
        }
        runCurrent()
        snapshot = status(AndroidInstallSessionState.Installing)
        changes.value++
        runCurrent()
        assertEquals(2, reads)
        assertEquals(snapshot, received.last())

        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(3, reads)
        assertEquals(2, received.size) // unchanged snapshots do not recompose the UI

        // Platform reconciliation, without an SDK callback, is discovered by pending polling.
        snapshot = status(AndroidInstallSessionState.Failed)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(4, reads)
        assertEquals(snapshot, received.last())
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(4, reads)
    }

    @Test fun foregroundCollectorCancellationStopsPollingAndRecollectionReadsAgain() = runTest {
        val changes = MutableStateFlow(0L)
        var snapshot = status(AndroidInstallSessionState.Installing)
        var reads = 0
        val updates = installStatusUpdates(changes) { reads++; snapshot }
        val first = backgroundScope.launch { updates.collect {} }
        runCurrent()
        assertEquals(1, reads)
        first.cancel()
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(1, reads)

        snapshot = status(AndroidInstallSessionState.Succeeded)
        val received = mutableListOf<AndroidInstallSessionStatus?>()
        backgroundScope.launch { updates.collect { received += it } }
        runCurrent()
        assertEquals(2, reads)
        assertEquals(listOf<AndroidInstallSessionStatus?>(snapshot), received)
    }

    private fun status(state: AndroidInstallSessionState) = AndroidInstallSessionStatus(10, 7, state, null)
}
