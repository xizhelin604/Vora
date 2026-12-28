/*
 * Vora for Android — package isolation and coexistence contract tests. GPLv3.
 */
package com.spectrafilm.app

import android.content.Context
import android.content.ContextWrapper
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.w3c.dom.Document
import org.w3c.dom.Element

/**
 * Verifies that Vora ships under the independent applicationId `com.vora.camera` while
 * preserving the `com.spectrafilm.app` source namespace (JNI & ProGuard stability), and
 * that FileProvider authorities / manifests never hardcode `com.spectrafilm.app`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PackageIsolationTest {

    private val androidNs = "http://schemas.android.com/apk/res/android"

    @Test
    fun fileProviderAuthorityUsesRuntimePackageName() {
        val appContext: Context = RuntimeEnvironment.getApplication()
        assertEquals("com.vora.camera", appContext.packageName)
        assertEquals("com.vora.camera.sharedsources", SharedSourceCopies.authority(appContext))

        assertTrue(
            SharedSourceCopies.isCopy(
                appContext,
                "content://com.vora.camera.sharedsources/shared/abc-photo.dng",
            ),
        )
        assertFalse(
            SharedSourceCopies.isCopy(
                appContext,
                "content://com.spectrafilm.app.sharedsources/shared/abc-photo.dng",
            ),
        )

        val customPkgContext = object : ContextWrapper(appContext) {
            override fun getPackageName(): String = "com.example.custom.camera"
        }
        assertEquals(
            "com.example.custom.camera.sharedsources",
            SharedSourceCopies.authority(customPkgContext),
        )
    }

    @Test
    fun manifestsUseApplicationIdPlaceholderForProvidersAndPermissions() {
        val mainManifest = xml("app/src/main/AndroidManifest.xml").documentElement
        val mainProviders = elements(mainManifest, "provider")
        assertTrue("expected at least one provider", mainProviders.isNotEmpty())
        for (provider in mainProviders) {
            val auth = provider.getAttributeNS(androidNs, "authorities")
            assertFalse("hardcoded legacy authority: $auth", auth.contains("com.spectrafilm.app"))
            assertTrue("authority must use \${applicationId}: $auth", auth.startsWith("\${applicationId}."))
        }
        assertEquals(
            "\${applicationId}.sharedsources",
            mainProviders.single {
                it.getAttributeNS(androidNs, "name") == "androidx.core.content.FileProvider"
            }.getAttributeNS(androidNs, "authorities"),
        )

        for (path in listOf("app/src/main/AndroidManifest.xml", "app/src/androidTest/AndroidManifest.xml")) {
            val doc = xml(path).documentElement
            for (provider in elements(doc, "provider")) {
                val auth = provider.getAttributeNS(androidNs, "authorities")
                assertFalse("hardcoded legacy authority in $path: $auth", auth.contains("com.spectrafilm.app"))
            }
            for (perm in elements(doc, "permission")) {
                val name = perm.getAttributeNS(androidNs, "name")
                assertFalse("hardcoded legacy permission in $path: $name", name.contains("com.spectrafilm.app"))
            }
        }
    }

    @Test
    fun gradleSeparatesApplicationIdFromNamespace() {
        val buildGradle = repoFile("app/build.gradle.kts").readText()
        assertTrue(
            "namespace must remain com.spectrafilm.app for JNI/ProGuard compatibility",
            buildGradle.contains("""namespace = "com.spectrafilm.app""""),
        )
        assertTrue(
            "applicationId must be com.vora.camera",
            buildGradle.contains("""applicationId = "com.vora.camera""""),
        )
    }

    private fun elements(parent: Element, tag: String): List<Element> {
        val nodes = parent.getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun xml(relativePath: String): Document =
        DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder().parse(repoFile(relativePath))

    private fun repoFile(relativePath: String): File {
        var current: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (current != null) {
            val candidate = File(current, relativePath)
            if (candidate.exists()) return candidate
            current = current.parentFile
        }
        throw AssertionError("Could not locate $relativePath")
    }
}
