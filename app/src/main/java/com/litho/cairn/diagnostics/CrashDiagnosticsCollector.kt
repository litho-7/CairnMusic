package com.litho.cairn.diagnostics

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.Debug
import android.os.Looper
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import com.litho.cairn.BuildConfig
import com.litho.cairn.core.CairnServiceLocator
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Collects crash-time or diagnostic runtime metadata without forcing lazy service initialization
 * and without leaking user secrets, plugin credentials, or file/song personal paths.
 */
object CrashDiagnosticsCollector {

    private const val MAX_THREADS_IN_DUMP = 60
    private const val MAX_FRAMES_PER_THREAD = 80
    private const val MAX_LOGCAT_BYTES = 256 * 1024

    data class CrashSnapshot(
        val crashId: String,
        val timestampMs: Long,
        val timestampIso: String,
        val localTimeDisplay: String,
        val analysis: CrashStackAnalyzer.CrashAnalysis,
        val threadName: String,
        val threadId: Long,
        val threadState: String,
        val isMainThread: Boolean,
        val appInfo: Map<String, String>,
        val deviceInfo: Map<String, String>,
        val memoryAndStorage: Map<String, String>,
        val appState: Map<String, String>,
        val exitReasons: List<String>,
        val breadcrumbs: List<CairnLogger.Breadcrumb>,
        val recentLogs: List<CairnLogger.LogEntry>,
        val allThreadsDump: String,
        val logcatTail: String
    )

    data class DiagnosticSnapshot(
        val timestampMs: Long,
        val timestampIso: String,
        val localTimeDisplay: String,
        val appInfo: Map<String, String>,
        val deviceInfo: Map<String, String>,
        val memoryAndStorage: Map<String, String>,
        val appState: Map<String, String>,
        val exitReasons: List<String>,
        val breadcrumbs: List<CairnLogger.Breadcrumb>,
        val recentLogs: List<CairnLogger.LogEntry>,
        val logcatTail: String
    )

    fun collectCrashSnapshot(
        context: Context,
        crashingThread: Thread,
        throwable: Throwable
    ): CrashSnapshot {
        val now = System.currentTimeMillis()
        val analysis = CrashStackAnalyzer.analyze(throwable, BuildConfig.FLAVOR)
        val safeSimple = analysis.simpleName.replace(Regex("[^A-Za-z0-9_.-]"), "_").ifEmpty { "Error" }
        val fileTs = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(now))
        val crashId = "${fileTs}_${safeSimple}"

        val mainThread = runCatching { Looper.getMainLooper().thread }.getOrNull()
        val isMain = mainThread != null && crashingThread.id == mainThread.id

        return CrashSnapshot(
            crashId = crashId,
            timestampMs = now,
            timestampIso = formatIsoUtc(now),
            localTimeDisplay = formatLocal(now),
            analysis = analysis,
            threadName = crashingThread.name,
            threadId = crashingThread.id,
            threadState = crashingThread.state.name,
            isMainThread = isMain,
            appInfo = collectAppInfo(context),
            deviceInfo = collectDeviceInfo(context),
            memoryAndStorage = collectMemoryAndStorage(context),
            appState = collectAppState(context),
            exitReasons = collectHistoricalExitReasons(context),
            breadcrumbs = CairnLogger.snapshotBreadcrumbs(),
            recentLogs = CairnLogger.snapshotRecentLogs(),
            allThreadsDump = collectAllThreadsDump(crashingThread, mainThread),
            logcatTail = collectLogcatTail()
        )
    }

    fun collectAbnormalExitSnapshot(
        context: Context,
        eventTimestampMs: Long,
        simpleName: String,
        exceptionClass: String,
        message: String,
        threadName: String,
        isMainThread: Boolean,
        stackTraceText: String,
        hints: List<String>,
        lastActiveScreenOverride: String? = null
    ): CrashSnapshot {
        val ts = eventTimestampMs.takeIf { it > 0L } ?: System.currentTimeMillis()
        val safeSimple = simpleName.replace(Regex("[^A-Za-z0-9_.-]"), "_").ifEmpty { "AbnormalExit" }
        val fileTs = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(ts))
        val crashId = "${fileTs}_${safeSimple}"
        val sanitizedMessage = LogSanitizer.sanitize(message)
        val sanitizedTrace = LogSanitizer.sanitize(stackTraceText)
        val fingerprint = "exit_${safeSimple.lowercase(Locale.US)}_${ts / 1000L}"

        val analysis = CrashStackAnalyzer.CrashAnalysis(
            exceptionClass = exceptionClass,
            simpleName = simpleName,
            message = sanitizedMessage,
            rootCauseClass = exceptionClass,
            rootCauseSimpleName = simpleName,
            rootCauseMessage = sanitizedMessage,
            causeChain = listOf(
                CrashStackAnalyzer.CauseNode(
                    index = 0,
                    exceptionClass = exceptionClass,
                    message = sanitizedMessage,
                    topFrame = lastActiveScreenOverride
                )
            ),
            appFrames = emptyList(),
            fingerprint = fingerprint,
            hints = hints,
            isThemeRelated = false,
            fullStackTrace = sanitizedTrace
        )

        val stateMap = collectAppState(context).toMutableMap()
        if (!lastActiveScreenOverride.isNullOrBlank()) {
            stateMap["lastResumedActivity"] = lastActiveScreenOverride
        }

        return CrashSnapshot(
            crashId = crashId,
            timestampMs = ts,
            timestampIso = formatIsoUtc(ts),
            localTimeDisplay = formatLocal(ts),
            analysis = analysis,
            threadName = threadName,
            threadId = -1L,
            threadState = "TERMINATED",
            isMainThread = isMainThread,
            appInfo = collectAppInfo(context),
            deviceInfo = collectDeviceInfo(context),
            memoryAndStorage = collectMemoryAndStorage(context),
            appState = stateMap,
            exitReasons = collectHistoricalExitReasons(context),
            breadcrumbs = CairnLogger.snapshotBreadcrumbs(),
            recentLogs = CairnLogger.snapshotRecentLogs(),
            allThreadsDump = "(Process already terminated prior to startup detection; see stacktrace.txt for system trace.)",
            logcatTail = collectLogcatTail()
        )
    }

    fun collectDiagnosticSnapshot(context: Context): DiagnosticSnapshot {
        val now = System.currentTimeMillis()
        return DiagnosticSnapshot(
            timestampMs = now,
            timestampIso = formatIsoUtc(now),
            localTimeDisplay = formatLocal(now),
            appInfo = collectAppInfo(context),
            deviceInfo = collectDeviceInfo(context),
            memoryAndStorage = collectMemoryAndStorage(context),
            appState = collectAppState(context),
            exitReasons = collectHistoricalExitReasons(context),
            breadcrumbs = CairnLogger.snapshotBreadcrumbs(),
            recentLogs = CairnLogger.snapshotRecentLogs(),
            logcatTail = collectLogcatTail()
        )
    }

    private fun collectAppInfo(context: Context): Map<String, String> = linkedMapOf<String, String>().apply {
        put("applicationId", BuildConfig.APPLICATION_ID)
        put("versionName", BuildConfig.VERSION_NAME)
        put("baseVersionName", BuildConfig.BASE_VERSION_NAME)
        put("versionCode", BuildConfig.VERSION_CODE.toString())
        put("versionChannel", BuildConfig.VERSION_CHANNEL)
        put("flavor", BuildConfig.FLAVOR)
        put("buildType", BuildConfig.BUILD_TYPE)
        put("debug", BuildConfig.DEBUG.toString())
        put("isFullFlavor", BuildConfig.IS_FULL.toString())
        put("gitCommit", BuildConfig.GIT_COMMIT)
        put("processName", currentProcessName(context))
        put("pid", Process.myPid().toString())
        val uptimeMs = (SystemClock.elapsedRealtime() - CairnLogger.processStartElapsedMs).coerceAtLeast(0L)
        put("processUptimeMs", uptimeMs.toString())
    }

    private fun collectDeviceInfo(context: Context): Map<String, String> = linkedMapOf<String, String>().apply {
        put("manufacturer", Build.MANUFACTURER)
        put("brand", Build.BRAND)
        put("model", Build.MODEL)
        put("device", Build.DEVICE)
        put("hardware", Build.HARDWARE)
        put("product", Build.PRODUCT)
        put("supportedAbis", Build.SUPPORTED_ABIS.joinToString(", "))
        put("androidRelease", Build.VERSION.RELEASE ?: "unknown")
        put("sdkInt", Build.VERSION.SDK_INT.toString())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            put("securityPatch", Build.VERSION.SECURITY_PATCH)
        }
        put("buildDisplay", Build.DISPLAY)
        put("buildFingerprint", Build.FINGERPRINT)
        put("locale", Locale.getDefault().toLanguageTag())
        put("timezone", TimeZone.getDefault().id)
        val dm = context.resources.displayMetrics
        val cfg = context.resources.configuration
        put("screenResolution", "${dm.widthPixels}x${dm.heightPixels}")
        put("densityDpi", dm.densityDpi.toString())
        put("fontScale", cfg.fontScale.toString())
        put(
            "orientation",
            when (cfg.orientation) {
                Configuration.ORIENTATION_LANDSCAPE -> "landscape"
                Configuration.ORIENTATION_PORTRAIT -> "portrait"
                else -> "undefined"
            }
        )
        val night = (cfg.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        put("nightMode", if (night) "yes" else "no")
    }

    private fun collectMemoryAndStorage(context: Context): Map<String, String> = linkedMapOf<String, String>().apply {
        val rt = Runtime.getRuntime()
        val maxMem = rt.maxMemory()
        val totalMem = rt.totalMemory()
        val freeMem = rt.freeMemory()
        val usedMem = (totalMem - freeMem).coerceAtLeast(0L)
        val pct = if (maxMem > 0L) (usedMem * 100L / maxMem) else 0L
        put("jvmMaxMb", formatMb(maxMem))
        put("jvmAllocatedMb", formatMb(totalMem))
        put("jvmUsedMb", formatMb(usedMem))
        put("jvmFreeMb", formatMb(freeMem))
        put("jvmHeapUtilizationPct", "$pct%")
        put("nativeHeapAllocatedMb", formatMb(Debug.getNativeHeapAllocatedSize()))

        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            if (am != null) {
                val mi = ActivityManager.MemoryInfo()
                am.getMemoryInfo(mi)
                put("systemAvailRamMb", formatMb(mi.availMem))
                put("systemTotalRamMb", formatMb(mi.totalMem))
                put("systemLowMemory", mi.lowMemory.toString())
                put("systemThresholdMb", formatMb(mi.threshold))
            }
        }

        runCatching {
            val stat = StatFs(context.filesDir.absolutePath)
            put("internalStorageFreeMb", formatMb(stat.availableBytes))
            put("internalStorageTotalMb", formatMb(stat.totalBytes))
        }

        runCatching {
            val dbFile = context.getDatabasePath("cairn_music.db")
            put("databaseExists", dbFile.exists().toString())
            if (dbFile.exists()) {
                put("databaseSizeBytes", dbFile.length().toString())
            }
        }
    }

    private fun collectAppState(context: Context): Map<String, String> = linkedMapOf<String, String>().apply {
        put("lastResumedActivity", CairnLogger.lastResumedActivity ?: "none")

        runCatching {
            val prefs = context.getSharedPreferences("cairn_prefs", Context.MODE_PRIVATE)
            put("themeMode", prefs.getInt("key_theme_mode", -100).toString())
            put("themeSource", prefs.getInt("theme_source", 0).toString())
            put("themeCoverEnabled", prefs.getBoolean("theme_cover_enabled", false).toString())
            put("statusBarLyricEnabled", prefs.getBoolean("status_bar_lyric_enabled", false).toString())
            put("preferredQuality", prefs.getString("preferred_quality", "standard") ?: "standard")
        }

        runCatching {
            val playerPrefs = context.getSharedPreferences("cairn_player_prefs", Context.MODE_PRIVATE)
            put("playerDynamicBg", playerPrefs.getBoolean("dynamic_background", false).toString())
            put("playerWaveformMode", playerPrefs.getString("waveform_display_mode", "OFF") ?: "OFF")
            put("playerPullToDismiss", playerPrefs.getBoolean("pull_to_dismiss_enabled", false).toString())
            put("playerTapLyricSeek", playerPrefs.getBoolean("tap_lyric_to_seek", false).toString())
        }

        val locator = CairnServiceLocator.peekIfInitialized()
        put("serviceLocatorInitialized", (locator != null).toString())
        if (locator != null) {
            runCatching {
                val pb = locator.playbackController.state.value
                put("playbackIsPlaying", pb.isPlaying.toString())
                put("playbackIsBuffering", pb.isBuffering.toString())
                put("playbackIsResolving", pb.isResolving.toString())
                put("playbackQueueSize", pb.queue.size.toString())
                put("playbackIndex", pb.currentIndex.toString())
                put("playbackPositionMs", pb.positionMs.toString())
                put("playbackDurationMs", pb.durationMs.toString())
                put("playbackRepeatMode", pb.repeatMode.toString())
                put("playbackShuffle", pb.shuffleEnabled.toString())
                pb.currentTrack?.let { track ->
                    put("currentTrackSourceType", track.sourceType.name)
                    track.platformCode?.let { put("currentTrackPlatform", it) }
                    track.mimeType?.let { put("currentTrackMimeType", it) }
                    put("currentTrackDurationMs", track.durationMs.toString())
                }
                pb.lastError?.let { put("playbackLastError", LogSanitizer.truncate(LogSanitizer.sanitize(it), 200)) }
            }
            runCatching {
                put("localTracksCount", locator.repository.localTracks.value.size.toString())
                put("playlistsCount", locator.repository.playlists.value.size.toString())
                put("isScanningLibrary", locator.repository.isScanning.value.toString())
            }
            runCatching {
                if (locator.flavorCapabilities.isOnlineEnabled) {
                    val plugins = locator.flavorCapabilities.onlineSourceEngine.plugins.value
                    put("installedPluginsCount", plugins.size.toString())
                    put(
                        "installedPluginsSummary",
                        plugins.joinToString("; ") { "${it.id}@${it.version}(enabled=${it.enabled},prio=${it.priority})" }
                    )
                }
            }
        }
    }

    private fun collectHistoricalExitReasons(context: Context): List<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        return runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return emptyList()
            am.getHistoricalProcessExitReasons(context.packageName, 0, 5).map { info ->
                val ts = formatLocal(info.timestamp)
                val desc = info.description?.let { LogSanitizer.truncate(LogSanitizer.sanitize(it), 120) }.orEmpty()
                "$ts | pid=${info.pid} | proc=${info.processName} | reason=${exitReasonName(info.reason)} | status=${info.status} | rssKb=${info.rss} | $desc"
            }
        }.getOrDefault(emptyList())
    }

    private fun exitReasonName(reason: Int): String = when (reason) {
        1 -> "EXIT_SELF"
        2 -> "SIGNALED"
        3 -> "LOW_MEMORY"
        4 -> "CRASH"
        5 -> "CRASH_NATIVE"
        6 -> "ANR"
        7 -> "INITIALIZATION_FAILURE"
        8 -> "PERMISSION_CHANGE"
        9 -> "EXCESSIVE_RESOURCE_USAGE"
        10 -> "USER_REQUESTED"
        11 -> "USER_STOPPED"
        12 -> "DEPENDENCY_DIED"
        13 -> "OTHER"
        else -> "REASON_$reason"
    }

    private fun collectAllThreadsDump(crashingThread: Thread, mainThread: Thread?): String {
        val allTraces = runCatching { Thread.getAllStackTraces() }.getOrElse { return "Failed to capture thread dump: ${it.message}" }
        val sorted = allTraces.entries.sortedWith(
            compareBy<Map.Entry<Thread, Array<StackTraceElement>>>(
                { it.key.id != crashingThread.id },
                { mainThread == null || it.key.id != mainThread.id },
                { it.key.name }
            )
        )
        val sb = StringBuilder(4096)
        sb.append("Total threads: ").append(sorted.size).append('\n')
        sorted.take(MAX_THREADS_IN_DUMP).forEach { (thread, frames) ->
            sb.append('\n')
            sb.append('"').append(thread.name).append('"')
            sb.append(" id=").append(thread.id)
            sb.append(" state=").append(thread.state)
            sb.append(" daemon=").append(thread.isDaemon)
            if (thread.id == crashingThread.id) sb.append(" [CRASHING]")
            if (mainThread != null && thread.id == mainThread.id) sb.append(" [MAIN]")
            sb.append('\n')
            frames.take(MAX_FRAMES_PER_THREAD).forEach { frame ->
                sb.append("    at ").append(frame.toString()).append('\n')
            }
            if (frames.size > MAX_FRAMES_PER_THREAD) {
                sb.append("    ... ").append(frames.size - MAX_FRAMES_PER_THREAD).append(" more frames\n")
            }
        }
        if (sorted.size > MAX_THREADS_IN_DUMP) {
            sb.append("\n... ").append(sorted.size - MAX_THREADS_IN_DUMP).append(" more threads omitted\n")
        }
        return LogSanitizer.sanitize(sb.toString())
    }

    private fun collectLogcatTail(): String {
        val pid = Process.myPid()
        val withPid = runLogcatCommand(listOf("logcat", "-d", "-t", "400", "-v", "threadtime", "--pid=$pid"))
        if (!withPid.isNullOrBlank()) return withPid
        val fallback = runLogcatCommand(listOf("logcat", "-d", "-t", "300", "-v", "threadtime"))
        return fallback ?: "(logcat unavailable on this device/build)"
    }

    private fun runLogcatCommand(cmd: List<String>): String? {
        return runCatching {
            val process = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()
            val sb = StringBuilder(8192)
            val readerThread = Thread({
                runCatching {
                    BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { reader ->
                        var line = reader.readLine()
                        while (line != null && sb.length < MAX_LOGCAT_BYTES) {
                            sb.append(line).append('\n')
                            line = reader.readLine()
                        }
                    }
                }
            }, "cairn-logcat-reader").apply { isDaemon = true }
            readerThread.start()

            val finished = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                process.waitFor(1500L, TimeUnit.MILLISECONDS)
            } else {
                readerThread.join(1500L)
                true
            }
            if (!finished) {
                process.destroy()
            } else {
                readerThread.join(300L)
            }
            val raw = sb.toString().trim()
            if (raw.isEmpty()) null else LogSanitizer.sanitize(raw)
        }.getOrNull()
    }

    fun currentProcessName(context: Context): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { Application.getProcessName() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
        }
        runCatching {
            File("/proc/self/cmdline").readBytes()
                .takeWhile { it != 0.toByte() }
                .toByteArray()
                .toString(StandardCharsets.UTF_8)
                .trim()
        }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
        return context.packageName
    }

    private fun formatIsoUtc(timestampMs: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return fmt.format(Date(timestampMs))
    }

    fun formatLocalTime(timestampMs: Long): String = formatLocal(timestampMs)

    private fun formatLocal(timestampMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(Date(timestampMs))

    private fun formatMb(bytes: Long): String =
        String.format(Locale.US, "%.1f MB", bytes.toDouble() / (1024.0 * 1024.0))
}
