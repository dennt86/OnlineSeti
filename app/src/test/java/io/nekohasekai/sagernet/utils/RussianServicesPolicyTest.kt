package app.qthrone.mobile.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RussianServicesPolicyTest {
    @Test fun russianAppModeAddsInstalledPackagesWithoutReplacingExistingBypassExceptions() {
        val result = RussianServicesPolicy.appFilter(
            existingEnabled = true,
            existingBypass = true,
            existingPackages = listOf("custom.direct", "removed.package"),
            russianDirectEnabled = true,
            russianPackages = listOf("com.vk", "com.ozon"),
            installedPackages = setOf("custom.direct", "com.vk", "com.ozon"),
        )

        assertTrue(result.enabled)
        assertTrue(result.bypass)
        assertEquals(listOf("custom.direct", "com.vk", "com.ozon"), result.packages)
    }

    @Test fun russianAppModeSuspendsWhitelistTemporarilyAndOffRestoresIt() {
        val whileEnabled = RussianServicesPolicy.appFilter(
            existingEnabled = true,
            existingBypass = false,
            existingPackages = listOf("only.this.app.uses.vpn"),
            russianDirectEnabled = true,
            russianPackages = listOf("com.vk"),
            installedPackages = setOf("only.this.app.uses.vpn", "com.vk"),
        )
        assertTrue(whileEnabled.enabled)
        assertTrue(whileEnabled.bypass)
        assertEquals(listOf("com.vk"), whileEnabled.packages)

        val restored = RussianServicesPolicy.appFilter(
            existingEnabled = true,
            existingBypass = false,
            existingPackages = listOf("only.this.app.uses.vpn"),
            russianDirectEnabled = false,
            russianPackages = listOf("com.vk"),
            installedPackages = setOf("only.this.app.uses.vpn", "com.vk"),
        )
        assertFalse(restored.bypass)
        assertEquals(listOf("only.this.app.uses.vpn"), restored.packages)
    }
}
