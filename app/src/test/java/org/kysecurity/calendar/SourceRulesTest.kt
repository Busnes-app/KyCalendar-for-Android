package org.kysecurity.calendar

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** Repository rules that a compiler can't check (AGENTS.md Local Contracts, design §2). */
class SourceRulesTest {
    private val module = File(System.getProperty("moduleDir") ?: error("moduleDir not set"))
    private val src = File(module, "src")

    @Test
    fun coreHasNoAndroidImports() {
        val core = File(src, "main/java/org/kysecurity/calendar/core")
        val offenders = core.walk().filter { it.extension == "kt" }
            .filter { f -> f.readLines().any { it.startsWith("import android") || it.startsWith("import androidx") } }
            .map { it.name }.toList()
        assertEquals(emptyList<String>(), offenders)
    }

    @Test
    fun demoTouchesNoNetworkDiskOrKeystore() {
        val demo = File(src, "main/java/org/kysecurity/calendar/core/DemoCalendar.kt").readLines()
        val imports = demo.filter { it.startsWith("import ") }
        // core.view is pure layout: no Android, network or storage (coreHasNoAndroidImports).
        assertTrue(imports.all { it.startsWith("import java.time.") || it.startsWith("import org.kysecurity.calendar.core.view.") }, "demo imports: $imports")
    }

    @Test
    fun manifestsDeclareNoCustomSchemeAndKeepHardening() {
        val manifests = src.walk().filter { it.name == "AndroidManifest.xml" }.toList()
        assertTrue(manifests.isNotEmpty())
        for (m in manifests) {
            val schemes = Regex("""android:scheme="([^"]+)"""").findAll(m.readText()).map { it.groupValues[1] }.toList()
            assertTrue(schemes.all { it == "https" }, "${m.path} declares a custom scheme: $schemes")
        }
        val main = File(src, "main/AndroidManifest.xml").readText()
        for (rule in listOf(
            """android:allowBackup="false"""",
            """android:fullBackupContent="false"""",
            """android:dataExtractionRules="@xml/data_extraction_rules"""",
            """android:usesCleartextTraffic="false"""",
            """android:networkSecurityConfig="@xml/network_security_config"""",
        )) {
            assertTrue(main.contains(rule), "main manifest lost $rule")
        }
    }

    @Test
    fun recentsNeverShowContent() {
        val activity = File(src, "main/java/org/kysecurity/calendar/MainActivity.kt").readText()
        assertTrue(activity.contains("setRecentsScreenshotEnabled(false)"))
    }

    @Test
    fun noGoogleServicesDependency() {
        val build = File(module, "build.gradle.kts").readText()
        for (banned in listOf("com.google.firebase", "com.google.android.gms", "com.google.mlkit", "google-services")) {
            assertTrue(!build.contains(banned), "app/build.gradle.kts names $banned")
        }
    }
}
