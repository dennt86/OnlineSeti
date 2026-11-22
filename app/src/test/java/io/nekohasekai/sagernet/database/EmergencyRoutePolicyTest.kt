package app.qthrone.mobile.database

import app.qthrone.mobile.route.OutboundIds
import app.qthrone.mobile.route.RouteProfile
import app.qthrone.mobile.route.RouteRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class EmergencyRoutePolicyTest {
    @Test fun emergencyProfileRoutesEverythingToProxyWithoutMutatingSavedRoutes() {
        val saved = RouteProfile().apply {
            default_outbound_id = OutboundIds.DIRECT
            rules.add(RouteRule().apply { action = "reject" })
        }

        val emergency = EmergencyRoutePolicy.profile(saved, true)

        assertNotSame(saved, emergency)
        assertEquals(OutboundIds.PROXY, emergency.default_outbound_id)
        assertTrue(emergency.rules.isEmpty())
        assertEquals(OutboundIds.DIRECT, saved.default_outbound_id)
        assertEquals(1, saved.rules.size)
    }

    @Test fun disablingEmergencyModeRestoresTheOriginalProfile() {
        val saved = RouteProfile()
        assertSame(saved, EmergencyRoutePolicy.profile(saved, false))
    }

    @Test fun emergencyModeDisablesPerAppFiltersAndLanBypassOnlyTemporarily() {
        assertEquals(false, EmergencyRoutePolicy.applyPerAppFilter(true, true))
        assertEquals(true, EmergencyRoutePolicy.applyPerAppFilter(false, true))
        assertEquals(false, EmergencyRoutePolicy.bypassLan(true, true))
        assertEquals(true, EmergencyRoutePolicy.bypassLan(false, true))
    }
}
