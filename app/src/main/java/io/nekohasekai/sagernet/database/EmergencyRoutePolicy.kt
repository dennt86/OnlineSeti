package app.qthrone.mobile.database

import app.qthrone.mobile.route.OutboundIds
import app.qthrone.mobile.route.RouteProfile

/** Temporary dashboard override. It never mutates the user's saved routing profile. */
internal object EmergencyRoutePolicy {
    fun profile(profile: RouteProfile, enabled: Boolean): RouteProfile {
        if (!enabled) return profile
        return profile.copy().apply {
            default_outbound_id = OutboundIds.PROXY
            rules.clear()
        }
    }

    fun bypassLan(enabled: Boolean, configured: Boolean) = !enabled && configured
    fun applyPerAppFilter(enabled: Boolean, configured: Boolean) = !enabled && configured
}
