package app.qthrone.mobile.group

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Subscription endpoints must use TLS; normalize legacy HTTP links before saving or fetching them. */
internal object SubscriptionUrl {
    fun toHttps(value: String): String {
        val url = value.trim().toHttpUrlOrNull() ?: return value.trim()
        if (url.scheme != "http") return url.toString()
        return url.newBuilder().scheme("https").apply {
            if (url.port == 80) port(443)
        }.build().toString()
    }
}
