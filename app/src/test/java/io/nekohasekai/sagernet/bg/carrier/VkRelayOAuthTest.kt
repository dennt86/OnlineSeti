package app.qthrone.mobile.bg.carrier

import org.junit.Assert.*
import org.junit.Test
import java.net.URI

class VkRelayOAuthTest {
    @Test fun acceptsOnlyMatchingVkCallback() {
        assertEquals("test-token" to 3600L,VkRelayOAuth.tokenFields("https://oauth.vk.com/blank.html#access_token=test-token&expires_in=3600&state=expected","expected"))
        // CSQTTR's VK callback does not include state; the first-party callback is still valid.
        assertEquals("test-token" to 3600L,VkRelayOAuth.tokenFields("https://oauth.vk.ru/blank.html#access_token=test-token&expires_in=3600","expected"))
        assertNull(VkRelayOAuth.tokenFields("https://oauth.vk.com/blank.html#access_token=test-token&state=wrong","expected"))
        assertNull(VkRelayOAuth.tokenFields("https://example.com/blank.html#access_token=test-token&state=expected","expected"))
    }
    @Test fun acceptsFirstPartyQueryCallbackWhenVkDoesNotUseFragment() {
        assertEquals("query-token" to 0L,VkRelayOAuth.tokenFields("https://oauth.vk.ru/blank.html?access_token=query-token","expected"))
    }
    @Test fun rejectsLookalikesAndInsecureRedirects() {
        assertTrue(VkRelayOAuth.trustedHttps(URI("https://login.vk.com/?act=grant_access")))
        for(url in listOf("http://vk.com/","https://vk.com.example.com/","https://vk.com@evil.test/","https://vk.com:8443/")) {
            assertFalse(VkRelayOAuth.trustedHttps(URI(url)))
        }
    }
    @Test fun extractsHtmlAuthorizationRedirect() {
        assertEquals("https://login.vk.com/?act=grant_access&x=1",VkRelayOAuth.nextAuthorizeUrl("<a href=\"https://login.vk.com/?act=grant_access&amp;x=1\">"))
    }

    @Test fun interactiveUrlMatchesCsqttAndCarriesState() {
        val state="state-fixture"
        val url=VkRelayAccount.authorizeUrl(state)
        assertTrue(url.startsWith("https://oauth.vk.ru/authorize?"))
        assertTrue(url.contains("client_id=7793118"))
        assertTrue(url.contains("scope=1073737727"))
        assertTrue(url.contains("display=page"))
        assertTrue(url.endsWith("state=$state"))
    }

    @Test fun silentScraperUrlMatchesCsqttEndpoint() {
        assertEquals("https://oauth.vk.com/authorize?client_id=7793118&display=mobile&redirect_uri=https%3A%2F%2Foauth.vk.ru%2Fblank.html&response_type=token&scope=1073737727&v=5.199&revoke=1",
            VkRelayRequests.AUTO_JS_SCRAPE_AUTHORIZE_URL)
    }

    @Test fun tokenMustComeFromVkRedirectAndMatchRequestState() {
        val url="https://oauth.vk.ru/blank.html#access_token=token-fixture&expires_in=0&state=state-fixture"
        assertEquals("token-fixture" to 0L,VkRelayOAuth.tokenFields(url,"state-fixture"))
        assertNull(VkRelayOAuth.tokenFields(url,"other-state"))
        assertNull(VkRelayOAuth.tokenFields(url.replace("oauth.vk.ru","evil.test"),"state-fixture"))
        assertEquals("token-fixture" to 0L,VkRelayOAuth.tokenFields(url.replace("&state=state-fixture",""),null))
    }
}
