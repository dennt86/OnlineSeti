package app.qthrone.mobile.group

import app.qthrone.mobile.database.SubUserInfo
import org.junit.Assert.*
import org.junit.Test

class SubscriptionExpiryTest {
    private val now = 1_800_000_000L
    private val previous = SubUserInfo(valid = true, expire = now)

    @Test fun deadlineIsExclusive() {
        assertFalse(previous.isExpired(now - 1))
        assertTrue(previous.isExpired(now))
        assertTrue(previous.isExpired(now + 1))
        assertFalse(SubUserInfo().isExpired(now))
    }

    @Test fun abortedAnnouncementPreservesExpiry() {
        for (text in listOf("", " ", "\r\n", "\u00a0", "base64:", "base64:IA==", "Тест")) {
            val info = SubscriptionMetadata.read({ key ->
                when (key) {
                    "Announce" -> text
                    "Profile-Title" -> "Demo"
                    else -> ""
                }
            }, "")
            val updated = info.onAbortedRefresh(previous)
            assertEquals(now, SubUserInfo.parse(updated.toJsonString()).expire)
            assertEquals("Demo", updated.title)
            if (text == "Тест") assertEquals(text, updated.announce)
        }
    }

    @Test fun missingOrMalformedDeadlineCannotClearDate() {
        for (header in listOf("total=0", "total=100; expire=", "total=100; expire=99999999999999999999")) {
            val info = SubUserInfo.parseHeader(header)
            assertEquals(now, info.onAbortedRefresh(previous).expire)
        }
    }

    @Test fun explicitDeadlineWinsFromHeadersAndComments() {
        for ((value, expected) in listOf("0" to 0L, "1800000060" to now + 60, "1800000060000" to now + 60)) {
            val header = "total=50; expire=$value"
            val fromHeader = SubscriptionMetadata.read({ if (it == "Subscription-UserInfo") header else "" }, "")
            val fromComment = SubscriptionMetadata.read({ "" }, "# subscription-userinfo: $header")
            for (info in listOf(fromHeader, fromComment)) {
                val merged = info.onAbortedRefresh(previous)
                assertEquals(expected, merged.expire)
                assertEquals(50L, merged.total)
            }
        }
    }
}
