package app.qthrone.mobile.bg.carrier

import org.junit.Assert.*
import org.junit.Test

class ConnectionProgressTest {
    @Test fun oldProfilesNeverSupplyProgress() {
        for (stage in NativeConnectionStage.values()) {
            val status = NativeConnectionStatus.Snapshot(7L, stage)
            assertEquals(connectionProgress(null, 8L), connectionProgress(status, 8L))
            assertTrue(connectionProgress(status, 7L).isNotBlank())
        }
    }

    @Test fun readyTransportStillNeedsTraffic() {
        val status = NativeConnectionStatus.Snapshot(7L, NativeConnectionStage.CONNECTED)
        assertEquals("Проверяем передачу данных…", connectionProgress(status, 7L))
        assertTrue(connectionProgress(status.copy(stage = NativeConnectionStage.VK_RESET), 7L).contains("VK"))
    }
}
