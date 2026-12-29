package app.qthrone.mobile

import app.qthrone.mobile.bg.autoselector.AutoSelectorStatus
import org.junit.Assert.*
import org.junit.Test

class UpdateInterruptionTest {
    @Test fun historyDropsCachedAndRepeatedProbesAndResetsOnHandover() {
        val h = app.qthrone.mobile.bg.autoselector.RouteLatencyHistory(1000)
        fun record(at: Long, ok: Long = at, tag: String = "a", paused: Boolean = false) =
            h.observe(tag, AutoSelectorStatus.Member(1, tag, averageMs = 120, probes = 1,
                lastProbeMs = at, lastOkMs = ok), paused)
        record(600)
        record(700)
        record(1100)
        record(1100)
        record(1200, 1100)
        assertEquals(listOf(120, 0), h.snapshot())
        assertEquals(h.snapshot(), AutoSelectorStatus.parse(AutoSelectorStatus(latencyHistory = h.snapshot()).toJson()).latencyHistory)
        repeat(30) { record(1300L + it) }
        assertEquals(24, h.snapshot().size)
        record(1400, tag = "b")
        assertTrue(h.snapshot().isEmpty())
        record(1500, tag = "b")
        record(1600, tag = "b", paused = true)
        assertTrue(h.snapshot().isEmpty())
    }

    @Test fun diagnosticsSeparateProbeWindowFromConnectionErrors() {
        val member = AutoSelectorStatus.Member(1, "pool", state = "degraded", selected = true,
            probes = 48, samples = 6, failures = 1, dialFail = 2, averageMs = 390)
        val line = member.mobileLine("WDTT Plus")
        assertTrue(line.contains("сбоев 1 из 6"))
        assertTrue(line.contains("ошибок подключения подряд 2"))
        assertFalse(line.contains("48"))
        assertFalse(member.copy(dialFail = 0).mobileLine("WDTT Plus").contains("подряд"))
        assertEquals("на Wi-Fi стабильно ниже задержка", AutoSelectorStatus.switchExplanation("stable Wi-Fi latency"))
        assertEquals("резерв после ошибки подключения", AutoSelectorStatus.switchExplanation("failover succeeded"))
        assertEquals("причина не указана", AutoSelectorStatus.switchExplanation("unknown diagnostic"))
    }

    @Test fun pollingCannotRefreshAnOldPingOrPromoteATimeout() {
        val ok = AutoSelectorStatus.Member(1, "pool", state = "ok", probes = 1,
            averageMs = 1993, lastProbeMs = 100_999L, lastOkMs = 100_999L)
        assertEquals(100L, ok.successfulProbeSeconds)
        assertEquals(100L, ok.copy(lastOkMs = 115_000L).successfulProbeSeconds)
        assertNull(ok.copy(lastProbeMs = 115_000L).successfulProbeSeconds)
        assertNull(ok.copy(state = "degraded", lastError = "timeout").successfulProbeSeconds)
        assertNull(ok.copy(probes = 0).successfulProbeSeconds)
    }

    @Test fun onlyMatchingPackageDeathCanResume() {
        assertTrue(UpdateInterruption.matches(33, 10, 100000, 99600))
        assertTrue(UpdateInterruption.matches(34, 16, 100000, 100020))
        assertFalse(UpdateInterruption.matches(34, 10, 100000, 99600))
        assertFalse(UpdateInterruption.matches(33, 10, 100000, 30000))
        assertFalse(UpdateInterruption.matches(33, 4, 100000, 99600))
        assertFalse(UpdateInterruption.matches(29, 10, 100000, 99600))
    }

    @Test fun timeoutDoesNotDisplayCachedPingAsLive() {
        val member = AutoSelectorStatus.Member(1, "pool-1-0", state = "degraded",
            probes = 3, averageMs = 442, lastError = "timeout")
        val report = member.mobileLine("MRTT")
        assertEquals("MRTT (резерв) · тайм-аут", report)
        assertEquals(report, AutoSelectorStatus.parse(AutoSelectorStatus(mobileReport = report).toJson()).mobileReport)
        assertTrue(member.copy(selected = true, state = "ok", lastError = "").mobileLine("MRTT").contains("442 мс"))
    }

    @Test fun comparisonUsesOnlyAvailableEvidence() {
        val a = AutoSelectorStatus.Member(1, "h", state="ok", qualified=true, averageMs=114,
            samples=5, probes=5, lastOkMs=100000, lastProbeMs=100000)
        val b = a.copy(id=2, tag="v", averageMs=83)
        val status = AutoSelectorStatus(selectedId=1, members=listOf(a,b))
        fun summary(other: AutoSelectorStatus.Member) = status.copy(members=listOf(a,other)).comparisonSummary(100000)!!
        assertEquals(true, summary(b).contains("114 мс"))
        assertEquals(true, summary(b.copy(failures=1)).contains("доля ошибок"))
        assertEquals(true, summary(b.copy(lastProbeMs=1000)).contains("свежих"))
        assertEquals(true, summary(b.copy(qualified=false)).contains("отбор"))
        assertEquals(null, status.copy(pinnedId=1).comparisonSummary(100000))
        assertEquals(null, status.copy(suspended=true).comparisonSummary(100000))
    }
}
