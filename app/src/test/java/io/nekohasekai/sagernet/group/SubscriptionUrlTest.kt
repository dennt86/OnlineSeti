package app.qthrone.mobile.group

import app.qthrone.mobile.ktx.isNetworkUnavailableBeforeResponse
import app.qthrone.mobile.ui.OnlinesetiLinks
import java.net.ConnectException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionUrlTest {
    @Test fun upgradesHttpAndPreservesPathQueryAndFragment() {
        assertEquals(
            "https://example.com/sub?token=abc#profile",
            SubscriptionUrl.toHttps(" http://example.com/sub?token=abc#profile "),
        )
    }

    @Test fun upgradesDefaultHttpPortAndPreservesNonDefaultPort() {
        assertEquals("https://example.com/path", SubscriptionUrl.toHttps("http://example.com:80/path"))
        assertEquals("https://example.com:8080/path", SubscriptionUrl.toHttps("http://example.com:8080/path"))
    }

    @Test fun leavesHttpsAndInvalidTextUnchangedApartFromWhitespace() {
        assertEquals("https://example.com/sub", SubscriptionUrl.toHttps(" https://example.com/sub "))
        assertEquals("not a url", SubscriptionUrl.toHttps(" not a url "))
    }

    @Test fun localProxyRetryUsesOnlyTrustedSubscriptionEndpoints() {
        val token = "x".repeat(32)
        assertTrue(OnlinesetiLinks.isSubscriptionUrl("https://openseti.ru/bundle/$token"))
        assertFalse(OnlinesetiLinks.isSubscriptionUrl("https://openseti.ru.evil.org/bundle/$token"))
        assertFalse(OnlinesetiLinks.isSubscriptionUrl("http://openseti.ru/bundle/$token"))
        assertFalse(OnlinesetiLinks.isSubscriptionUrl("https://openseti.ru:8443/bundle/$token"))
        assertFalse(OnlinesetiLinks.isSubscriptionUrl("https://openseti.ru/connect.html"))
    }

    @Test fun localProxyRetryStopsAfterReceivingHttpOrEncounteringTlsFailure() {
        assertTrue(isNetworkUnavailableBeforeResponse(ConnectException(), receivedResponse = false))
        assertTrue(isNetworkUnavailableBeforeResponse(SocketTimeoutException(), receivedResponse = false))
        assertFalse(isNetworkUnavailableBeforeResponse(SocketTimeoutException(), receivedResponse = true))
        assertFalse(isNetworkUnavailableBeforeResponse(SSLHandshakeException("TLS"), receivedResponse = false))
    }
}
