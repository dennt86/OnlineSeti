package app.qthrone.mobile.ui

import app.qthrone.mobile.bg.autoselector.AutoSelectorStatus
import app.qthrone.mobile.database.ProxyEntity
import app.qthrone.mobile.ui.test.TestUiState

/** One display policy for the dashboard, server labels and row colours. */
internal class ProfileLatency(
    private val connected: Boolean,
    private val selector: AutoSelectorStatus,
    private val tests: TestUiState,
) {
    fun forProfile(id: Long, saved: Int): Int {
        if (connected && selector.active && id > 0 && id == selector.selectedId) {
            if (selector.suspended || selector.membersQualified == 0 ||
                (selector.membersTotal > 0 && selector.membersProbed >= selector.membersTotal && selector.membersAlive == 0)
            ) return 0
            return selector.selectedAverageMs.coerceAtLeast(0)
        }
        val row = tests.rows[id]?.takeUnless { tests.testCurrent } ?: return saved
        if (row.failed || (row.error.isNotEmpty() && !ProxyEntity.isTestAborted(row.error))) return -1
        return row.latency.takeIf { row.ok && it > 0 } ?: saved
    }
}
