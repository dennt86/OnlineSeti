package app.qthrone.mobile.bg.proto

import app.qthrone.mobile.bg.autoselector.AutoSelectorStatus
import org.junit.Assert.*
import org.junit.Test

class ReserveStartupTest {
    @Test fun workersAndReserveOverlapBeforeProbes() = kotlinx.coroutines.runBlocking {
        val workers = kotlinx.coroutines.CompletableDeferred<Unit>()
        val reserve = kotlinx.coroutines.CompletableDeferred<Unit>()
        var warmed = false
        kotlinx.coroutines.withTimeout(3000) {
            warmUpWithReserves(
                warmUp = { workers.complete(Unit); reserve.await(); warmed = true },
                startOthers = { workers.await(); reserve.complete(Unit) },
            )
        }
        assertTrue(warmed)
    }

    @Test fun historyKeepsFiveLatestEventsAndReadsOldSnapshots() {
        val events = (1..7).map { "Узел $it" }
        val state = AutoSelectorStatus(switchHistory = events)
        assertEquals(events.takeLast(5), AutoSelectorStatus.parse(state.toJson()).switchHistory)
        assertTrue(AutoSelectorStatus.parse("{}").switchHistory.isEmpty())
    }

    @Test fun dnsChangeUsesOnlyProviderLabels() {
        val config = """{"dns":{"servers":[{"type":"https","tag":"dns-remote","server":"8.8.8.8"}]}}"""
        assertEquals("Remote DNS transport changed: quic/custom -> https/google",
            DnsDiagnostics.remoteChange(config, "quic://private.example/secret"))
        assertNull(DnsDiagnostics.remoteChange(config, "https://private.example/secret"))
        assertNull(DnsDiagnostics.remoteChange("{}", "1.1.1.1"))
    }
}
