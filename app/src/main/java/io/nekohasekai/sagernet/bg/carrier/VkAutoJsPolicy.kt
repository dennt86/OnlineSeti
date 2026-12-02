package app.qthrone.mobile.bg.carrier

import app.qthrone.mobile.database.ProxyGroup

/** Auto JS belongs to a live subscription profile and a VK session explicitly linked in this app. */
internal object VkAutoJsPolicy {
    fun available(
        group: ProxyGroup?,
        accountLinked: Boolean,
        needsRelink: Boolean,
        nowSeconds: Long = System.currentTimeMillis() / 1000,
    ): Boolean {
        if (group?.isSubscription != true || !accountLinked || needsRelink) return false
        val info = group.subInfo
        if (info.expire > 0 && info.expire <= nowSeconds) return false
        // A zero total means unlimited. Missing usage metadata is treated as unknown, not expired.
        if (info.hasQuota && info.total > 0 && info.remaining <= 0) return false
        return true
    }
}
