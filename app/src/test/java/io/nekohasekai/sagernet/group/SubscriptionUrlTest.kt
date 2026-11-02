package app.qthrone.mobile.group

import org.junit.Assert.assertEquals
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
}
