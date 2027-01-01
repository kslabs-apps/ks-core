package com.ks.utility.voice.android

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VoiceManifestPrivacyTest {
    @Test
    fun manifestHasZeroInternetPermissionAndOptionalMicFeature() {
        val manifest = File("src/main/AndroidManifest.xml")
        assertTrue(manifest.isFile, "Expected AndroidManifest.xml at ${manifest.absolutePath}")
        val doc = DocumentBuilderFactory.newInstance()
            .apply { isNamespaceAware = true }
            .newDocumentBuilder()
            .parse(manifest)

        val permissions = mutableListOf<String>()
        val permNodes = doc.getElementsByTagName("uses-permission")
        for (i in 0 until permNodes.length) {
            val node = permNodes.item(i)
            val name = node.attributes.getNamedItemNS("http://schemas.android.com/apk/res/android", "name")?.nodeValue
            if (name != null) permissions.add(name)
        }

        assertFalse(permissions.contains("android.permission.INTERNET"), "Must never declare INTERNET permission")
        assertFalse(
            permissions.contains("android.permission.ACCESS_NETWORK_STATE"),
            "Must never declare ACCESS_NETWORK_STATE",
        )
        assertEquals(listOf("android.permission.RECORD_AUDIO"), permissions)

        val features = doc.getElementsByTagName("uses-feature")
        var foundOptionalMic = false
        for (i in 0 until features.length) {
            val attrs = features.item(i).attributes
            val name = attrs.getNamedItemNS("http://schemas.android.com/apk/res/android", "name")?.nodeValue
            val required = attrs.getNamedItemNS("http://schemas.android.com/apk/res/android", "required")?.nodeValue
            if (name == "android.hardware.microphone" && required == "false") {
                foundOptionalMic = true
            }
        }
        assertTrue(foundOptionalMic, "Microphone hardware feature must be declared with android:required=\"false\"")
    }
}
