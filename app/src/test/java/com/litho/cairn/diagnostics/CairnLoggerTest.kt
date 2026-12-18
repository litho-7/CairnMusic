package com.litho.cairn.diagnostics

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CairnLoggerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @After
    fun tearDown() {
        CairnLogger.resetForTesting()
    }

    @Test
    fun sanitizesSecretsInLogsAndBreadcrumbs() {
        val raw = "GET https://api.example.com/song?id=1&token=abc999&sig=xyz Authorization: Bearer secretToken123"
        val sanitized = LogSanitizer.sanitize(raw)
        assertFalse(sanitized.contains("abc999"))
        assertFalse(sanitized.contains("xyz"))
        assertFalse(sanitized.contains("secretToken123"))
        assertTrue(sanitized.contains("<redacted>"))
    }

    @Test
    fun enforcesRingLimitsAndRotatesDiskLogs() {
        val logDir = tempFolder.newFolder("logs")
        CairnLogger.initForTesting(
            logDir = logDir,
            maxFileBytes = 512L,
            maxFiles = 3,
            mirrorToAndroidLog = false
        )

        repeat(450) { idx ->
            CairnLogger.i("TestTag", "Log line number $idx with padding payload for rotation test")
        }
        repeat(120) { idx ->
            CairnLogger.breadcrumb("NAV", "Screen $idx")
        }

        CairnLogger.flushBlocking(2000L)

        val recentLogs = CairnLogger.snapshotRecentLogs()
        assertEquals(400, recentLogs.size)
        assertTrue(recentLogs.first().message.contains("50"))
        assertTrue(recentLogs.last().message.contains("449"))

        val crumbs = CairnLogger.snapshotBreadcrumbs()
        assertEquals(100, crumbs.size)
        assertEquals("Screen 20", crumbs.first().message)
        assertEquals("Screen 119", crumbs.last().message)

        val files = CairnLogger.getLogFiles()
        assertTrue(files.isNotEmpty())
        assertTrue(files.size <= 3)
        assertEquals("cairn.log", files.first().name)

        CairnLogger.clearLogs()
        assertTrue(CairnLogger.snapshotRecentLogs().isEmpty())
        assertTrue(CairnLogger.getLogFiles().isEmpty())
    }
}
