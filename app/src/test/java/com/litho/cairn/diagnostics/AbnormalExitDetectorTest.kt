package com.litho.cairn.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

class AbnormalExitDetectorTest {

    @Test
    fun capturesNativeCrashAndAnrWhileFilteringNormalAndDuplicateExits() {
        val now = 1_800_000_000_000L
        val pkg = "com.litho.cairn"

        val nativeCrash = AbnormalExitDetector.ExitCandidate(
            timestampMs = now - 5_000L,
            pid = 1001,
            processName = pkg,
            reason = AbnormalExitDetector.REASON_CRASH_NATIVE,
            status = 11, // SIGSEGV
            importance = 100,
            pssKb = 48_000L,
            rssKb = 92_000L,
            description = "Native crash in libquickjs.so"
        )
        assertTrue(
            AbnormalExitDetector.shouldCaptureExit(
                candidate = nativeCrash,
                mainProcessName = pkg,
                lastHandledExitTs = 0L,
                existingCrashTimestamps = emptyList(),
                nowMs = now
            )
        )

        // Already recorded by CairnCrashHandler within 15s dedup window -> skip
        assertFalse(
            AbnormalExitDetector.shouldCaptureExit(
                candidate = nativeCrash,
                mainProcessName = pkg,
                lastHandledExitTs = 0L,
                existingCrashTimestamps = listOf(nativeCrash.timestampMs - 3_000L),
                nowMs = now
            )
        )

        // Crash subprocess exits are ignored
        val crashSubproc = nativeCrash.copy(processName = "$pkg:crash")
        assertFalse(
            AbnormalExitDetector.shouldCaptureExit(
                candidate = crashSubproc,
                mainProcessName = pkg,
                lastHandledExitTs = 0L,
                existingCrashTimestamps = emptyList(),
                nowMs = now
            )
        )

        // LMK, SIGKILL (IDE stop/reinstall), SIGTERM, and user exits must NOT trigger false positives
        val bgLmk = nativeCrash.copy(reason = AbnormalExitDetector.REASON_LOW_MEMORY, importance = 400)
        val fgLmk = bgLmk.copy(importance = 100)
        val ideSigkill = nativeCrash.copy(reason = AbnormalExitDetector.REASON_SIGNALED, status = 9, importance = 100)
        val ideSigterm = nativeCrash.copy(reason = AbnormalExitDetector.REASON_SIGNALED, status = 15, importance = 100)
        val signalSigabrt = nativeCrash.copy(reason = AbnormalExitDetector.REASON_SIGNALED, status = 6, importance = 100)
        val anrExit = nativeCrash.copy(reason = AbnormalExitDetector.REASON_ANR, status = 0)
        assertFalse(AbnormalExitDetector.shouldCaptureExit(bgLmk, pkg, 0L, emptyList(), now))
        assertFalse(AbnormalExitDetector.shouldCaptureExit(fgLmk, pkg, 0L, emptyList(), now))
        assertFalse(AbnormalExitDetector.shouldCaptureExit(ideSigkill, pkg, 0L, emptyList(), now))
        assertFalse(AbnormalExitDetector.shouldCaptureExit(ideSigterm, pkg, 0L, emptyList(), now))
        assertTrue(AbnormalExitDetector.shouldCaptureExit(signalSigabrt, pkg, 0L, emptyList(), now))
        assertTrue(AbnormalExitDetector.shouldCaptureExit(anrExit, pkg, 0L, emptyList(), now))

        // Normal user exit (reason=10) is ignored
        val userRequested = nativeCrash.copy(reason = 10)
        assertFalse(AbnormalExitDetector.shouldCaptureExit(userRequested, pkg, 0L, emptyList(), now))

        val classified = AbnormalExitDetector.classifyExit(nativeCrash)
        assertNotNull(classified)
        assertEquals("NativeCrash", classified!!.simpleName)
        assertTrue(classified.isNativeCrash)
        assertTrue(classified.displayTitle.contains("SIGSEGV"))
    }

    @Test
    fun extractsReadableSummaryFromBinaryProtobufTombstoneAndUtf8AnrTrace() {
        // 1. Plain UTF-8 ANR trace
        val anrText = "DALVIK THREADS (42):\n\"main\" prio=5 tid=1 Blocked\n  at com.litho.cairn.MainActivity.onCreate(MainActivity.kt:64)"
        val parsedAnr = AbnormalExitDetector.extractReadableTrace(
            anrText.toByteArray(StandardCharsets.UTF_8),
            isNativeCrash = false
        )
        assertFalse(parsedAnr.isBinaryProtobuf)
        assertTrue(parsedAnr.readableText.contains("DALVIK THREADS"))

        // 2. Synthetic binary protobuf Tombstone (length-delimited strings + nested message + NUL bytes)
        val pb = ByteArrayOutputStream()
        fun writeStringField(out: ByteArrayOutputStream, fieldNum: Int, value: String) {
            val bytes = value.toByteArray(StandardCharsets.UTF_8)
            out.write((fieldNum shl 3) or 2)
            out.write(bytes.size)
            out.write(bytes)
        }
        val nested = ByteArrayOutputStream()
        writeStringField(nested, 1, "SIGSEGV")
        writeStringField(nested, 2, "JS_FreeRuntime")
        writeStringField(nested, 3, "/data/app/com.litho.cairn/lib/arm64/libquickjs.so")
        // Include a varint with 0x00 value to ensure NUL byte presence like real protobuf
        pb.write((1 shl 3) or 0)
        pb.write(0)
        writeStringField(pb, 2, "Abort message: use-after-free in QuickJS")
        val nestedBytes = nested.toByteArray()
        pb.write((3 shl 3) or 2)
        pb.write(nestedBytes.size)
        pb.write(nestedBytes)

        val parsedPb = AbnormalExitDetector.extractReadableTrace(pb.toByteArray(), isNativeCrash = true)
        assertTrue(parsedPb.isBinaryProtobuf)
        assertTrue(parsedPb.readableText.contains("SIGSEGV"))
        assertTrue(parsedPb.readableText.contains("JS_FreeRuntime"))
        assertTrue(parsedPb.readableText.contains("libquickjs.so"))
        assertTrue(parsedPb.readableText.contains("use-after-free"))
    }

    @Test
    fun roundTripsForegroundSessionMarker() {
        val encoded = AbnormalExitDetector.encodeForegroundSession(
            pid = 4321,
            timestampMs = 1_798_000_000_000L,
            lastActivity = "SearchActivity",
            appVersion = "1.0.0 (1000099)"
        )
        val decoded = AbnormalExitDetector.parseForegroundSessionLine(encoded)
        assertNotNull(decoded)
        assertEquals(4321, decoded!!.pid)
        assertEquals(1_798_000_000_000L, decoded.timestampMs)
        assertEquals("SearchActivity", decoded.lastActivity)
        assertEquals("1.0.0 (1000099)", decoded.appVersion)
    }
}
