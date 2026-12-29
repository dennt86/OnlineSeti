package app.qthrone.mobile.ui

import app.qthrone.mobile.bg.BaseService.State
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineDashboardTest {
    @Test fun noStartUntilNetworkReturns() {
        for (state in listOf(State.Idle, State.Stopped)) {
            assertFalse(canToggleVpn(state, offline = true))
            assertTrue(canToggleVpn(state, offline = false))
        }
    }

    @Test fun lossOfNetworkCannotTrapRunningVpn() {
        for (offline in listOf(true, false)) {
            assertTrue(canToggleVpn(State.Connected, offline))
            assertTrue(canToggleVpn(State.Connecting, offline))
            assertFalse(canToggleVpn(State.Stopping, offline))
        }
    }
}
