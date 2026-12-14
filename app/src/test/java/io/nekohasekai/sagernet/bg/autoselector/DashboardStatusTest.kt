package app.qthrone.mobile.bg.autoselector

import org.junit.Assert.assertEquals
import org.junit.Test

class DashboardStatusTest {
    @Test fun selectedLatencyDoesNotRequireMemberTable() {
        val status = AutoSelectorStatus(selectedId = 8, selectedAverageMs = 115)
        val restored = AutoSelectorStatus.parse(status.toJson())
        assertEquals(115, restored.selectedAverageMs)
        assertEquals(0, restored.members.size)
        assertEquals(0, AutoSelectorStatus.parse("{}").selectedAverageMs)
    }
}
