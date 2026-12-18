package com.litho.cairn.diagnostics

import java.io.PrintWriter
import java.io.StringWriter
import java.security.MessageDigest
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Pure-Kotlin stack trace analyzer that extracts the causal chain, maps `com.litho.cairn.*`
 * frames to likely repository source paths, and produces actionable triage hints.
 */
object CrashStackAnalyzer {

    private const val APP_PACKAGE_PREFIX = "com.litho.cairn."

    data class AppStackFrame(
        val className: String,
        val methodName: String,
        val fileName: String?,
        val lineNumber: Int,
        val probableSourcePath: String?
    ) {
        fun formattedLocation(): String {
            val path = probableSourcePath ?: fileName ?: className
            return if (lineNumber > 0) "$path:$lineNumber" else path
        }

        fun formattedSymbol(): String = "$className.$methodName"
    }

    data class CauseNode(
        val index: Int,
        val exceptionClass: String,
        val message: String?,
        val topFrame: String?,
        val isSuppressed: Boolean = false
    )

    data class CrashAnalysis(
        val exceptionClass: String,
        val simpleName: String,
        val message: String?,
        val rootCauseClass: String,
        val rootCauseSimpleName: String,
        val rootCauseMessage: String?,
        val causeChain: List<CauseNode>,
        val appFrames: List<AppStackFrame>,
        val fingerprint: String,
        val hints: List<String>,
        val isThemeRelated: Boolean,
        val fullStackTrace: String
    )

    fun analyze(throwable: Throwable, flavor: String): CrashAnalysis {
        val normalizedFlavor = if (flavor == "full") "full" else "store"
        val rawTrace = renderStackTrace(throwable)
        val fullTrace = LogSanitizer.sanitize(rawTrace)

        val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        val chainThrowables = ArrayList<Pair<Throwable, Boolean>>()
        collectCauseChain(throwable, isSuppressed = false, visited = visited, out = chainThrowables)

        val causeNodes = chainThrowables.mapIndexed { idx, (node, suppressed) ->
            val top = node.stackTrace.firstOrNull()?.toString()
            CauseNode(
                index = idx,
                exceptionClass = node.javaClass.name,
                message = node.message?.let(LogSanitizer::sanitize),
                topFrame = top,
                isSuppressed = suppressed
            )
        }

        // Prioritize root-cause frames first, then outer wrapper frames
        val seenFrameKeys = LinkedHashSet<String>()
        val extractedAppFrames = ArrayList<AppStackFrame>()
        val reversedPrimary = chainThrowables.filter { !it.second }.asReversed() + chainThrowables.filter { it.second }
        for ((node, _) in reversedPrimary) {
            for (el in node.stackTrace) {
                if (!el.className.startsWith(APP_PACKAGE_PREFIX)) continue
                val key = "${el.className}#${el.methodName}:${el.fileName}:${el.lineNumber}"
                if (seenFrameKeys.add(key)) {
                    extractedAppFrames.add(
                        AppStackFrame(
                            className = el.className,
                            methodName = el.methodName,
                            fileName = el.fileName,
                            lineNumber = el.lineNumber,
                            probableSourcePath = mapProbableSourcePath(el.className, el.fileName, normalizedFlavor)
                        )
                    )
                }
            }
        }

        val rootThrowable = chainThrowables.lastOrNull { !it.second }?.first ?: throwable
        val isThemeRelated = chainThrowables.any { (node, _) ->
            node.stackTrace.any { it.className.startsWith("com.litho.cairn.theme.") }
        }

        val hints = buildHints(chainThrowables.map { it.first }, extractedAppFrames)
        val fingerprint = computeFingerprint(
            rootThrowable.javaClass.name,
            extractedAppFrames.firstOrNull() ?: throwable.stackTrace.firstOrNull()?.let {
                AppStackFrame(it.className, it.methodName, it.fileName, it.lineNumber, null)
            }
        )

        return CrashAnalysis(
            exceptionClass = throwable.javaClass.name,
            simpleName = throwable.javaClass.simpleName.ifEmpty { "Throwable" },
            message = throwable.message?.let(LogSanitizer::sanitize),
            rootCauseClass = rootThrowable.javaClass.name,
            rootCauseSimpleName = rootThrowable.javaClass.simpleName.ifEmpty { "Throwable" },
            rootCauseMessage = rootThrowable.message?.let(LogSanitizer::sanitize),
            causeChain = causeNodes,
            appFrames = extractedAppFrames,
            fingerprint = fingerprint,
            hints = hints,
            isThemeRelated = isThemeRelated,
            fullStackTrace = fullTrace
        )
    }

    internal fun mapProbableSourcePath(
        className: String,
        fileName: String?,
        flavor: String
    ): String? {
        if (!className.startsWith(APP_PACKAGE_PREFIX)) return null
        val outerClass = className.substringBefore('$')
        val lastDot = outerClass.lastIndexOf('.')
        if (lastDot <= 0) return null
        val packagePath = outerClass.substring(0, lastDot).replace('.', '/')
        val resolvedFile = fileName?.takeIf { it.isNotBlank() }
            ?: "${outerClass.substring(lastDot + 1).removeSuffix("Kt")}.kt"

        val sourceSet = when {
            outerClass.startsWith("com.litho.cairn.plugin.") -> "full"
            outerClass == "com.litho.cairn.flavor.FlavorCapabilitiesProvider" -> {
                if (flavor == "full") "full" else "store"
            }
            else -> "main"
        }
        return "app/src/$sourceSet/java/$packagePath/$resolvedFile"
    }

    private fun collectCauseChain(
        throwable: Throwable,
        isSuppressed: Boolean,
        visited: MutableSet<Throwable>,
        out: MutableList<Pair<Throwable, Boolean>>
    ) {
        if (!visited.add(throwable)) return
        out.add(throwable to isSuppressed)
        throwable.cause?.let { cause ->
            collectCauseChain(cause, isSuppressed = false, visited = visited, out = out)
        }
        for (suppressed in throwable.suppressed) {
            collectCauseChain(suppressed, isSuppressed = true, visited = visited, out = out)
        }
    }

    private fun buildHints(
        throwables: List<Throwable>,
        appFrames: List<AppStackFrame>
    ): List<String> {
        val hints = LinkedHashSet<String>()
        val classesAndMsgs = throwables.joinToString("\n") {
            "${it.javaClass.name}: ${it.message.orEmpty()}"
        }
        val frameClasses = appFrames.joinToString("\n") { it.className }

        if (throwables.any { it is OutOfMemoryError } || classesAndMsgs.contains("OutOfMemoryError")) {
            hints.add("Memory exhaustion (OOM): inspect bitmap decoding, artwork cache limits, or large in-memory track/lyric buffers.")
        }
        if (classesAndMsgs.contains("SQLite", ignoreCase = true) ||
            frameClasses.contains("CairnDatabaseHelper")
        ) {
            hints.add("Database / SQLite failure: check schema version, migration SQL, WAL concurrency, or constraint violations in CairnDatabaseHelper.")
        }
        if (classesAndMsgs.contains("PlaybackException") ||
            classesAndMsgs.contains("ExoPlayer") ||
            frameClasses.contains("com.litho.cairn.player.")
        ) {
            hints.add("Media3 playback pipeline involved: inspect PlaybackController / CairnPlaybackService data source resolution and player state transitions.")
        }
        if (frameClasses.contains("com.litho.cairn.theme.")) {
            hints.add("Dynamic theme engine involved (`CairnTheme` / `ViewRetinter`): verify view tag consistency, nullability, and color token lookup.")
        }
        if (classesAndMsgs.contains("QuickJS", ignoreCase = true) ||
            frameClasses.contains("com.litho.cairn.plugin.")
        ) {
            hints.add("Full-flavor online source / QuickJS runtime involved: inspect JS bridge thread safety, timeout handling, or OkHttp response parsing.")
        }
        if (throwables.any { it is IllegalStateException } &&
            (classesAndMsgs.contains("Fragment", ignoreCase = true) ||
                classesAndMsgs.contains("Window", ignoreCase = true) ||
                classesAndMsgs.contains("BadTokenException") ||
                classesAndMsgs.contains("after onSaveInstanceState"))
        ) {
            hints.add("Lifecycle / Window state violation: check Fragment transaction commit timing, dialog dismiss/show after finish, or coroutine lifecycle scope.")
        }
        if (throwables.any { it is NullPointerException || it is ClassCastException || it is IndexOutOfBoundsException }) {
            hints.add("Direct state/invariant error (${throwables.last().javaClass.simpleName}): start from the top `com.litho.cairn` frame in Suspected Source Locations.")
        }
        if (throwables.any { it is SecurityException }) {
            hints.add("Permission or URI grant error: verify runtime audio/notification permissions or FileProvider URI flags.")
        }
        if (hints.isEmpty() && appFrames.isNotEmpty()) {
            hints.add("Start investigation at `${appFrames.first().formattedLocation()}` (`${appFrames.first().formattedSymbol()}`).")
        }
        return hints.toList()
    }

    private fun computeFingerprint(rootClass: String, topFrame: AppStackFrame?): String {
        val raw = if (topFrame != null) {
            "$rootClass@${topFrame.className}.${topFrame.methodName}:${topFrame.lineNumber}"
        } else {
            rootClass
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.take(6).joinToString("") { "%02x".format(it) }
    }

    private fun renderStackTrace(throwable: Throwable): String {
        val sw = StringWriter()
        val pw = PrintWriter(sw)
        throwable.printStackTrace(pw)
        pw.flush()
        return sw.toString()
    }
}
