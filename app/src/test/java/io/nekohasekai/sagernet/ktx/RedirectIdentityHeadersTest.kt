package app.qthrone.mobile.ktx

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RedirectIdentityHeadersTest {
    private val original = "https://subscription.example/path".toHttpUrl()
    private val headers = Headers.Builder()
        .add("User-Agent", "OnlineSeti")
        .add("x-hwid", "device-id")
        .add("x-device-os", "Android")
        .add("x-ver-os", "16")
        .add("x-device-model", "Phone")
        .add("X-OnlineSeti-Subscription", "full")
        .build()

    @Test
    fun sameOriginRedirectKeepsSubscriptionHeaders() {
        val redirected = "https://subscription.example/next".toHttpUrl()
        assertEquals("device-id", headersForRedirect(original, redirected, headers)["x-hwid"])
        assertEquals("full", headersForRedirect(original, redirected, headers)["X-OnlineSeti-Subscription"])
    }

    @Test
    fun crossOriginRedirectStripsDeviceIdentityButKeepsUserAgent() {
        val redirected = "https://cdn.example/next".toHttpUrl()
        val result = headersForRedirect(original, redirected, headers)
        assertNull(result["x-hwid"])
        assertNull(result["x-device-os"])
        assertNull(result["x-ver-os"])
        assertNull(result["x-device-model"])
        assertNull(result["X-OnlineSeti-Subscription"])
        assertEquals("OnlineSeti", result["User-Agent"])
    }

    @Test
    fun schemeOrPortChangeIsTreatedAsCrossOrigin() {
        assertNull(headersForRedirect(original, "http://subscription.example/path".toHttpUrl(), headers)["x-hwid"])
        assertNull(headersForRedirect(original, "https://subscription.example:8443/path".toHttpUrl(), headers)["x-hwid"])
    }
}
