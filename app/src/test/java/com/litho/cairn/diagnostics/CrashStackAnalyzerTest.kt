package com.litho.cairn.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashStackAnalyzerTest {

    @Test
    fun extractsRootCauseAndMapsFlavorSourcePaths() {
        val root = IllegalArgumentException("Bad media uri token=secret123")
        val outer = IllegalStateException("Playback failed", root)
        root.stackTrace = arrayOf(
            StackTraceElement(
                "com.litho.cairn.plugin.FullOnlineSourceEngine\$resolveStream\$2",
                "invokeSuspend",
                "FullOnlineSourceEngine.kt",
                275
            )
        )
        outer.stackTrace = arrayOf(
            StackTraceElement(
                "com.litho.cairn.player.PlaybackController",
                "playTracks",
                "PlaybackController.kt",
                215
            ),
            StackTraceElement(
                "com.litho.cairn.flavor.FlavorCapabilitiesProvider",
                "create",
                "FlavorCapabilitiesProvider.kt",
                30
            )
        )

        val analysis = CrashStackAnalyzer.analyze(outer, flavor = "full")
        assertEquals(IllegalStateException::class.java.name, analysis.exceptionClass)
        assertEquals(IllegalArgumentException::class.java.name, analysis.rootCauseClass)
        assertTrue(analysis.rootCauseMessage?.contains("<redacted>") == true)
        assertFalse(analysis.rootCauseMessage?.contains("secret123") == true)
        assertEquals(2, analysis.causeChain.size)

        val paths = analysis.appFrames.mapNotNull { it.probableSourcePath }
        assertTrue(paths.contains("app/src/full/java/com/litho/cairn/plugin/FullOnlineSourceEngine.kt"))
        assertTrue(paths.contains("app/src/main/java/com/litho/cairn/player/PlaybackController.kt"))
        assertTrue(paths.contains("app/src/full/java/com/litho/cairn/flavor/FlavorCapabilitiesProvider.kt"))

        val storeFlavorPath = CrashStackAnalyzer.mapProbableSourcePath(
            "com.litho.cairn.flavor.FlavorCapabilitiesProvider",
            "FlavorCapabilitiesProvider.kt",
            "store"
        )
        assertEquals("app/src/store/java/com/litho/cairn/flavor/FlavorCapabilitiesProvider.kt", storeFlavorPath)
    }

    @Test
    fun detectsThemeRelatedAndOomHints() {
        val oom = OutOfMemoryError("Failed to allocate bitmap")
        oom.stackTrace = arrayOf(
            StackTraceElement("com.litho.cairn.theme.CairnTheme", "capture", "CairnTheme.kt", 358)
        )

        val analysis = CrashStackAnalyzer.analyze(oom, flavor = "store")
        assertTrue(analysis.isThemeRelated)
        assertTrue(analysis.hints.any { it.contains("OOM") })
        assertTrue(analysis.hints.any { it.contains("CairnTheme") })
        assertFalse(analysis.fingerprint.isBlank())
    }

    @Test
    fun handlesCyclicSuppressedExceptionsSafely() {
        val a = RuntimeException("A")
        val b = RuntimeException("B", a)
        a.addSuppressed(b)

        val analysis = CrashStackAnalyzer.analyze(b, flavor = "store")
        assertTrue(analysis.causeChain.size >= 2)
    }
}
