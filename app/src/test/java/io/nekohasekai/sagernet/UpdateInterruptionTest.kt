package app.qthrone.mobile

import app.qthrone.mobile.bg.autoselector.AutoSelectorStatus
import org.junit.Assert.*
import org.junit.Test

class UpdateInterruptionTest {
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
}
