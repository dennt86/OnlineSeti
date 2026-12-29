package app.qthrone.mobile.ui

import app.qthrone.mobile.bg.autoselector.AutoSelectorStatus
import app.qthrone.mobile.ui.test.RowPhase
import app.qthrone.mobile.ui.test.RowState
import app.qthrone.mobile.ui.test.TestUiState
import org.junit.Assert.assertEquals
import org.junit.Test

class ProfileLatencyTest {
    @Test fun startupFailuresAreDistinctFromNetworkAndSiteFailures() {
        assertEquals(ProbeIssue.VK, ProbeIssue.from("MRTT: войдите в VK в настройках"))
        assertEquals(ProbeIssue.GROUP, ProbeIssue.from("WDTT Plus Auto JS требует профиль из действующей подписки и привязанный VK-аккаунт"))
        assertEquals(ProbeIssue.CALL, ProbeIssue.from("MRTT не подключился. Не удалось связаться с VK Звонками."))
        assertEquals(ProbeIssue.HTTP, ProbeIssue.from("HTTP test timed out"))
        assertEquals(ProbeIssue.DNS, ProbeIssue.from("lookup example.invalid: no such host"))
        assertEquals(null, ProbeIssue.from("unknown timeout"))
        assertEquals(null, ProbeIssue.from(""))
    }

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

    @Test fun transitionHidesOldAverageAndRejectionUntilNewProbe() {
        val member = AutoSelectorStatus.Member(4L, "fixture", probes = 3, lastError = "auth rejected")
        val rejected = selector.copy(members = listOf(member))
        fun display(status: AutoSelectorStatus) = ProfileLatency(true, status, tests).display(4L, 114)
        assertEquals(ProbeIssue.AUTH, display(rejected).issue)
        assertEquals(ProbeDisplay(0), display(rejected.copy(suspended = true)))
        assertEquals(ProbeDisplay(0), display(rejected.copy(members = listOf(member.copy(probes = 0)))))
        val refreshed = rejected.copy(members = listOf(member.copy(lastError = "")), selectedAverageMs = 83)
        assertEquals(ProbeDisplay(83), display(refreshed))
        assertEquals(ProbeIssue.TIMEOUT, display(rejected.copy(members = listOf(member.copy(lastError = "timeout")))).issue)
    }

    @Test fun cancelledOrTimedOutDoesNotReuseSavedPing() {
        fun result(reason: String) = ProfileLatency(false, selector, TestUiState(rows = mapOf(
            4L to RowState(RowPhase.DONE, error = reason)))).display(4L, 114)
        assertEquals(ProbeDisplay(0, ProbeIssue.CANCELLED), result("context canceled"))
        assertEquals(ProbeDisplay(-1, ProbeIssue.TIMEOUT), result("i/o timeout"))
        assertEquals(ProbeDisplay(0), result(""))
        assertEquals(ProbeDisplay(-1), result("unknown error"))
    }

    @Test fun currentTestDistinguishesConnectivityFromLatencyAndDoesNotExposeRawErrors() {
        assertEquals(ProbeDisplay(0), ProbeDisplay.current(TestUiState()))
        assertEquals(ProbeIssue.CANCELLED, ProbeDisplay.current(tests.copy(cancelled = true)).issue)
        assertEquals("Связь", ProbeDisplay.current(TestUiState(rows = mapOf(4L to
            RowState(RowPhase.DONE, latency = -2, ok = true)))).label)
        val auth = ProbeDisplay.error("authentication failed https://example.invalid/private")
        assertEquals(ProbeIssue.AUTH, auth.issue)
        assertEquals(false, auth.detail.contains("private"))
        assertEquals(null, ProbeDisplay.error("HTTP 403").issue)
        assertEquals(86, ProbeDisplay.current(tests).ms)
    }

    @Test fun wifiToLteDropsPreviousGenerationEvenIfItCompletesLate() {
        val network = ProbeNetworkEpoch()
        assertEquals(0L, network.observe(1, 1000))
        val at = network.observe(2, 2000)
        assertEquals(2000L, network.observe(2, 2100))
        val late = tests.copy(startedAt = 1500, finishedAt = 2200)
        val snapshot = ProfileLatency(true, selector, late, at, 2300)
        assertEquals(0, snapshot.forProfile(4L, 114))
        assertEquals(0, snapshot.forProfile(6L, 114))
        assertEquals(0, ProfileLatency(false, selector, late, at).forProfile(4L, 114))
        assertEquals(ProbeDisplay(0), ProbeDisplay.current(late, at))
        val fresh = late.copy(startedAt = 2100)
        assertEquals(86, ProbeDisplay.current(fresh, at).ms)
        assertEquals(ProbeIssue.CANCELLED, ProbeDisplay.current(fresh.copy(cancelled = true), at).issue)
        fun selected(t: Long, now: Long) = ProfileLatency(true, selector.copy(members = listOf(
            AutoSelectorStatus.Member(4L, "fixture", probes = 3, lastProbeMs = t, lastOkMs = t, state = "ok", averageMs = 134))), fresh, at, now).forProfile(4L,114)
        assertEquals(0, selected(1900, 2300))
        assertEquals(134, selected(2200, 2300))
        assertEquals(0, selected(2200, 80000))
    }

    @Test fun connectedWithoutTrafficIsNotDelivery() {
        assertEquals("Связь", ProbeDisplay(-2).label)
        assertEquals(false, receivingTraffic(true, 0))
        assertEquals(false, receivingTraffic(false, 1024))
        assertEquals(true, receivingTraffic(true, 1024))
        assertEquals(null, ProbeDisplay.error("HTTP 403 Forbidden").issue)
    }

    @Test fun noRowOrNewAttemptWithOldSuccessCannotReviveWifiRtt() {
        val noRows = TestUiState(testCurrent = true, startedAt = 2200)
        assertEquals(ProbeDisplay(0), ProbeDisplay.current(noRows, 2000))
        assertEquals(0, ProfileLatency(false, selector, noRows, 2000).forProfile(4L, 114))
        assertEquals(0, ProfileLatency(false, selector, noRows.copy(testCurrent = false), 2000).forProfile(4L, 114))
        val member = AutoSelectorStatus.Member(4L, "fixture", probes = 3, lastProbeMs = 2200,
            lastOkMs = 1900, state = "degraded", averageMs = 134)
        fun shown(m: AutoSelectorStatus.Member) = ProfileLatency(true, selector.copy(members = listOf(m)),
            noRows, 2000, 2300).forProfile(4L, 114)
        assertEquals(0, shown(member))
        assertEquals(0, shown(member.copy(lastOkMs = 2200, averageMs = 84)))
        assertEquals(134, shown(member.copy(lastOkMs = 2200)))
        assertEquals(-1, shown(member.copy(lastError = "timeout")))
    }
}
