package app.qthrone.mobile.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RussianAppBypassPresetTest {
    @Test
    fun firstBypassSelectionContainsOnlyPresetPackagesInstalledOnDevice() {
        val installed = setOf(
            "com.vkontakte.android",
            "ru.ozon.app.android",
            "org.telegram.messenger",
            "ru.sberbankmobile",
        )

        assertEquals(
            listOf("com.vkontakte.android", "ru.ozon.app.android"),
            RussianAppBypassPreset.initialSelection(
                existing = emptyList(),
                initialized = false,
                bypassMode = true,
                installedPackages = installed,
            ),
        )
    }

    @Test
    fun existingSelectionIsPreservedInsteadOfReplacedByPreset() {
        val existing = listOf("custom.package", "com.vkontakte.android")

        assertEquals(
            existing,
            RussianAppBypassPreset.initialSelection(
                existing = existing,
                initialized = false,
                bypassMode = true,
                installedPackages = RussianAppBypassPreset.packages,
            ),
        )
    }

    @Test
    fun deliberatelyClearedSelectionStaysEmptyAfterInitialization() {
        assertTrue(
            RussianAppBypassPreset.initialSelection(
                existing = emptyList(),
                initialized = true,
                bypassMode = true,
                installedPackages = RussianAppBypassPreset.packages,
            ).isEmpty(),
        )
    }

    @Test
    fun whitelistModeDoesNotSeedTheBypassPreset() {
        assertTrue(
            RussianAppBypassPreset.initialSelection(
                existing = emptyList(),
                initialized = false,
                bypassMode = false,
                installedPackages = RussianAppBypassPreset.packages,
            ).isEmpty(),
        )
    }

    @Test
    fun presetUsesExactPackageIdsAndDoesNotInferFromLabels() {
        assertTrue("com.vkontakte.android" in RussianAppBypassPreset.packages)
        assertFalse("ru.sberbankmobile" in RussianAppBypassPreset.packages)
        assertFalse("ru.anything.named.yandex" in RussianAppBypassPreset.packages)
    }
}
