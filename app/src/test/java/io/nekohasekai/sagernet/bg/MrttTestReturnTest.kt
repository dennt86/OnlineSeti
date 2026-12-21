package app.qthrone.mobile.bg

import org.junit.Assert.*
import org.junit.Test

class MrttTestReturnTest {
    @Test fun handoverDoesNotRenewTheDeadline() {
        val request = "15:1:1200000"
        assertEquals(MrttTestReturn(1, 200000), MrttTestReturn.parse(request, 15, 1000000))
        assertEquals(MrttTestReturn(1, 5000), MrttTestReturn.parse(request, 15, 1195000))
        assertEquals(MrttTestReturn(1, 0), MrttTestReturn.parse(request, 15, 1200001))
    }

    @Test fun refusesUnrelatedOrStaleTests() {
        for (marker in listOf("15:15:1200000", "16:1:1200000", "15:1:900000", "15:1:2000000",
                "15:-1:1200000", "15:1", "15:1:invalid")) {
            assertNull(MrttTestReturn.parse(marker, 15, 1000000))
        }
    }
}
