package app.qthrone.mobile.ui

import app.qthrone.mobile.bg.autoselector.AutoSelectorStatus
import app.qthrone.mobile.ui.test.RowPhase
import app.qthrone.mobile.ui.test.RowState
import app.qthrone.mobile.ui.test.TestUiState
import org.junit.Assert.assertEquals
import org.junit.Test

class ProfileLatencyTest {
    private val selector = AutoSelectorStatus(phase = AutoSelectorStatus.PHASE_RUNNING,
        selectedId = 4L, selectedAverageMs = 134, membersQualified = 1, membersAlive = 1)
    private val tests = TestUiState(rows = mapOf(
        4L to RowState(RowPhase.DONE, latency = 86, ok = true),
        5L to RowState(RowPhase.DONE, failed = true)
    ))

    @Test fun activeNodeUsesLiveAverageEvenWithAnOlderTest() {
        val snapshot = ProfileLatency(true, selector, tests)
        assertEquals(134, snapshot.forProfile(4L, 70))
        assertEquals(-1, snapshot.forProfile(5L, 88))
        assertEquals(60, snapshot.forProfile(6L, 60))
    }

    @Test fun manualAndDisconnectedUseServerTestAndIgnoreDiagnostics() {
        assertEquals(86, ProfileLatency(false, selector, tests).forProfile(4L, 70))
        assertEquals(86, ProfileLatency(true, AutoSelectorStatus.IDLE, tests).forProfile(4L, 70))
        assertEquals(70, ProfileLatency(true, AutoSelectorStatus.IDLE, tests.copy(testCurrent = true)).forProfile(4L, 70))
    }

    @Test fun switchingTransfersAverageAndSuspensionHidesIt() {
        val switched = ProfileLatency(true, selector.copy(selectedId = 5L, selectedAverageMs = 93), tests)
        assertEquals(86, switched.forProfile(4L, 70))
        assertEquals(93, switched.forProfile(5L, 88))
        assertEquals(0, ProfileLatency(true, selector.copy(suspended = true), tests).forProfile(4L, 70))
        assertEquals(0, ProfileLatency(true, selector.copy(membersQualified = 0), tests).forProfile(4L, 70))
    }
}
