package com.litho.cairn.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.zip.ZipInputStream

class CrashBundleZipperTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun formatsAgentMarkdownJsonAndPackagesOrderedZip() {
        val ex = IllegalStateException("Test \"quoted\"\nline\\path crash")
        ex.stackTrace = arrayOf(
            StackTraceElement("com.litho.cairn.MainActivity", "onCreate", "MainActivity.kt", 64)
        )
        val analysis = CrashStackAnalyzer.analyze(ex, flavor = "store")
        val snapshot = CrashDiagnosticsCollector.CrashSnapshot(
            crashId = "20261218_183000_IllegalStateException",
            timestampMs = 1797589800000L,
            timestampIso = "2026-12-18T10:30:00.000Z",
            localTimeDisplay = "2026-12-18 18:30:00.000 +0800",
            analysis = analysis,
            threadName = "main",
            threadId = 2L,
            threadState = "RUNNABLE",
            isMainThread = true,
            appInfo = mapOf(
                "applicationId" to "com.litho.cairn",
                "versionName" to "1.0.0",
                "versionCode" to "1",
                "flavor" to "store",
                "buildType" to "debug",
                "gitCommit" to "abcdef123456"
            ),
            deviceInfo = mapOf("model" to "Pixel", "sdkInt" to "35"),
            memoryAndStorage = mapOf("jvmUsedMb" to "32.0 MB", "jvmMaxMb" to "256.0 MB"),
            appState = mapOf("lastResumedActivity" to "MainActivity"),
            exitReasons = listOf("2026-12-18 | reason=CRASH"),
            breadcrumbs = listOf(CairnLogger.Breadcrumb(1797589799000L, "LIFECYCLE", "MainActivity.onCreate")),
            recentLogs = listOf(
                CairnLogger.LogEntry(1797589799500L, CairnLogger.Level.E, "MainActivity", "main", "Boom")
            ),
            allThreadsDump = "\"main\" id=2 state=RUNNABLE [CRASHING]\n    at com.litho.cairn.MainActivity.onCreate(MainActivity.kt:64)",
            logcatTail = "12-18 18:30:00.000 E/AndroidRuntime: Boom"
        )

        val summaryMd = CrashReportFormatter.formatCrashSummary(snapshot)
        assertTrue(summaryMd.contains("# CairnMusic Crash Summary"))
        assertTrue(summaryMd.contains("## App Stack Frames"))
        assertTrue(summaryMd.contains("app/src/main/java/com/litho/cairn/MainActivity.kt:64"))
        assertTrue(summaryMd.contains("## Included Files"))
        assertTrue(!summaryMd.contains("Agent", ignoreCase = true))

        val json = CrashReportFormatter.formatBundleJson(snapshot)
        assertTrue(json.contains("\"schemaVersion\": 1"))
        assertTrue(json.contains("\\\"quoted\\\""))
        assertTrue(json.contains("\\\\path"))
        assertTrue(json.contains("\"probableSourcePath\": \"app/src/main/java/com/litho/cairn/MainActivity.kt\""))

        val crashDir = tempFolder.newFolder("crash_dir")
        File(crashDir, CrashRecordStore.FILE_CRASH_SUMMARY).writeText(summaryMd, StandardCharsets.UTF_8)
        File(crashDir, CrashRecordStore.FILE_BUNDLE_JSON).writeText(json, StandardCharsets.UTF_8)
        File(crashDir, CrashRecordStore.FILE_STACKTRACE).writeText(analysis.fullStackTrace, StandardCharsets.UTF_8)
        File(crashDir, CrashRecordStore.FILE_THREADS).writeText(snapshot.allThreadsDump, StandardCharsets.UTF_8)
        File(crashDir, CrashRecordStore.FILE_BREADCRUMBS).writeText("crumb\n", StandardCharsets.UTF_8)
        File(crashDir, CrashRecordStore.FILE_ENVIRONMENT).writeText("env\n", StandardCharsets.UTF_8)
        File(crashDir, CrashRecordStore.FILE_APP_LOGS).writeText("logs\n", StandardCharsets.UTF_8)
        File(crashDir, CrashRecordStore.FILE_LOGCAT).writeText(snapshot.logcatTail, StandardCharsets.UTF_8)

        val logDir = tempFolder.newFolder("log_dir")
        File(logDir, "cairn.log").writeText("line 1\n", StandardCharsets.UTF_8)
        File(logDir, "cairn.1.log").writeText("old line\n", StandardCharsets.UTF_8)

        val zipBytes = ByteArrayOutputStream()
        CrashBundleZipper.writeCrashZip(crashDir, logDir, zipBytes)

        val entryNames = ArrayList<String>()
        ZipInputStream(ByteArrayInputStream(zipBytes.toByteArray())).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                entryNames.add(entry.name)
                entry = zis.nextEntry
            }
        }

        assertEquals(CrashRecordStore.FILE_CRASH_SUMMARY, entryNames[0])
        assertEquals(CrashRecordStore.FILE_BUNDLE_JSON, entryNames[1])
        assertTrue(entryNames.contains(CrashRecordStore.FILE_STACKTRACE))
        assertTrue(entryNames.contains(CrashRecordStore.FILE_THREADS))
        assertTrue(entryNames.contains("logs/cairn.log"))
        assertTrue(entryNames.contains("logs/cairn.1.log"))
    }
}
