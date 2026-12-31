package app.qthrone.mobile.ui.profiles

import app.qthrone.mobile.database.SubUserInfo
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

class SubscriptionCardUiTest {
    private val now = 1_800_000_000L

    @Test fun expiredDescriptionNeverUsesFutureTense() {
        for (expiry in listOf(now - 1, now)) {
            for (status in listOf("Истекла", "Expired")) {
                val info = SubUserInfo(valid = true, expire = expiry)
                assertEquals("$status, 12:00", info.expiryDescription(now, status, "12:00") {
                    error("Future date formatter called at or past deadline")
                })
            }
        }
    }

    @Test fun activeDescriptionKeepsStatusAndLocalizedDate() {
        val info = SubUserInfo(valid = true, expire = now + 1)
        assertEquals("Осталось 1 мин. Истекает: 12:00",
            info.expiryDescription(now, "Осталось 1 мин", "12:00") { "Истекает: $it" })
        assertEquals("1m left. Expires: 12:00",
            info.expiryDescription(now, "1m left", "12:00") { "Expires: $it" })
    }

    @Test fun unknownDateHasNoDescription() {
        assertEquals("", SubUserInfo().expiryDescription(now, "", "") { error("No date") })
    }

    private fun element(layout: String, name: String): Element {
        val file = File("src/main/res/layout/$layout.xml")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("*")
        return (0 until nodes.length).map { nodes.item(it) as Element }
            .single { it.getAttribute("android:id") == "@+id/$name" }
    }

    @Test fun titleAndExpiryWrapOnSeparateRows() {
        val title = element("layout_subscription_card", "sub_card_title")
        val expiry = element("layout_subscription_card", "sub_card_expiry_text")
        for (label in listOf(title, expiry)) {
            assertNotEquals("true", label.getAttribute("android:singleLine"))
            assertFalse(label.hasAttribute("android:maxLines"))
            assertFalse(label.hasAttribute("android:ellipsize"))
            assertEquals("wrap_content", label.getAttribute("android:layout_height"))
        }
        val row = expiry.parentNode as Element
        assertEquals("@+id/sub_card_expiry", row.getAttribute("android:id"))
        assertEquals("match_parent", row.getAttribute("android:layout_width"))
        assertEquals("vertical", (row.parentNode as Element).getAttribute("android:orientation"))
    }

    @Test fun actionTargetsRemainAccessible() {
        for (name in listOf("portal", "support")) {
            val view = element("layout_subscription_card", "sub_card_$name")
            for (dimension in listOf("width", "height")) {
                assertTrue(view.getAttribute("android:layout_$dimension").removeSuffix("dp").toInt() >= 48)
            }
            assertEquals("true", view.getAttribute("android:focusable"))
            assertEquals("@string/subinfo_$name", view.getAttribute("android:contentDescription"))
        }
        assertEquals("true", element("layout_profile_list", "profiles_empty_title")
            .getAttribute("android:accessibilityHeading"))
        assertEquals("false", element("layout_profile_list", "profiles_empty_update")
            .getAttribute("android:singleLine"))
    }
}
