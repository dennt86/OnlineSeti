package app.qthrone.mobile.update

import java.io.File
import java.io.IOException
import java.util.Properties
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UpdateManifestTest {
    private val properties = Properties().apply {
        File("../nb4a.properties").inputStream().use { load(it) }
    }
    private val code = properties.getProperty("VERSION_CODE").toLong() * 1000 + 999
    private val tag = "v" + properties.getProperty("VERSION_NAME")
    private val pro = properties.getProperty("PACKAGE_NAME")
    private val client = "$pro.client"

    private fun manifest(pkg: String) = JSONObject().put("schema", 1)
        .put("packageName", pkg).put("versionCode", code).put("minSdk", 26)

    @Test fun stableUpdateFromPreviousBuilds() {
        for (pkg in listOf(pro, client)) {
            for (installed in listOf(174999L, 175999L)) {
                assertTrue(UpdateChecker.isNewerCompatibleManifest(manifest(pkg), tag, pkg, installed, 35))
            }
        }
    }

    @Test fun sameOrOlderIsNotOffered() {
        for (pkg in listOf(pro, client)) {
            for (installed in listOf(code, code + 1)) {
                assertFalse(UpdateChecker.isNewerCompatibleManifest(manifest(pkg), tag, pkg, installed, 35))
            }
        }
    }

    @Test fun packageCannotCrossEditions() {
        for ((installed, other) in listOf(pro to client, client to pro)) {
            assertThrows(IOException::class.java) {
                UpdateChecker.isNewerCompatibleManifest(manifest(other), tag, installed, code - 1, 35)
            }
        }
    }

    @Test fun invalidManifestCannotBeInstalled() {
        for (invalid in listOf(manifest(pro).put("schema", 2), manifest(pro).put("versionCode", 0), JSONObject())) {
            assertThrows(IOException::class.java) {
                UpdateChecker.isNewerCompatibleManifest(invalid, tag, pro, code - 1, 35)
            }
        }
    }

    @Test fun sdkBoundaryIsInclusive() {
        assertTrue(UpdateChecker.isNewerCompatibleManifest(manifest(pro), tag, pro, code - 1, 26))
        assertFalse(UpdateChecker.isNewerCompatibleManifest(manifest(pro), tag, pro, code - 1, 25))
    }

    @Test fun missingInstalledAbiDoesNotSwitchToAnotherSplit() {
        val supported = arrayOf("arm64-v8a", "armeabi-v7a")
        val assets = JSONObject().put("armeabi-v7a", JSONObject()).put("universal", JSONObject())
        assertNull(UpdateChecker.selectAbi(assets, "arm64-v8a", supported))
        assertEquals("armeabi-v7a", UpdateChecker.selectAbi(assets, null, supported))
        assets.put("arm64-v8a", JSONObject())
        assertEquals("arm64-v8a", UpdateChecker.selectAbi(assets, null, supported))
        assertEquals("armeabi-v7a", UpdateChecker.selectAbi(assets, "armeabi-v7a", supported))
    }
}
