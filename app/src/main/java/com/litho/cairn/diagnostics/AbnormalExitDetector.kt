package com.litho.cairn.diagnostics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import androidx.annotation.RequiresApi
import com.litho.cairn.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Detects abnormal process terminations that bypassed [CairnCrashHandler] (such as Native SIGSEGV/SIGABRT
 * crashes, ANRs, foreground LMK kills, or sudden unclean exits on older Android versions) and archives
 * them into [CrashRecordStore] so they can be inspected and exported through [com.litho.cairn.ui.crash.CrashReportActivity].
 */
object AbnormalExitDetector {

    private const val PREFS_NAME = "cairn_diagnostics_prefs"
    private const val KEY_LAST_HANDLED_EXIT_TS = "last_handled_exit_ts"
    private const val KEY_LAST_PROMPTED_CRASH_ID = "last_prompted_crash_id"
    private const val DEDUP_WINDOW_MS = 15_000L
    private const val MAX_EXIT_AGE_MS = 7L * 24L * 60L * 60L * 1000L
    private const val MAX_TRACE_BYTES = 512 * 1024
    private const val MAX_PREVIOUS_LOG_BYTES = 96 * 1024

    const val FILE_RAW_TOMBSTONE = "tombstone.pb"
    const val FILE_RAW_EXIT_TRACE = "exit_trace.txt"

    data class ExitCandidate(
        val timestampMs: Long,
        val pid: Int,
        val processName: String,
        val reason: Int,
        val status: Int,
        val importance: Int,
        val pssKb: Long,
        val rssKb: Long,
        val description: String?
    )

    data class ClassifiedExit(
        val simpleName: String,
        val displayTitle: String,
        val exceptionClass: String,
        val summaryMessage: String,
        val hints: List<String>,
        val isNativeCrash: Boolean
    )

    data class StaleForegroundSession(
        val pid: Int,
        val timestampMs: Long,
        val lastActivity: String,
        val appVersion: String
    )

    private val detectionRanThisProcess = AtomicBoolean(false)

    /**
     * Checks system historical exit reasons (API 30+) and unclean foreground session markers
     * off the main thread. Returns a newly archived [CrashRecordStore.SavedCrashRecord] if an
     * unhandled silent crash was discovered and not yet prompted.
     */
    fun detectAndArchiveIfNeeded(context: Context): CrashRecordStore.SavedCrashRecord? {
        val appContext = context.applicationContext
        if (CairnCrashHandler.isCrashProcess(appContext)) return null
        if (!detectionRanThisProcess.compareAndSet(false, true)) return null

        // Ensure CairnLogger's startup foreground-sentinel rollover has completed before inspecting.
        CairnLogger.flushBlocking(800L)

        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastHandledExitTs = prefs.getLong(KEY_LAST_HANDLED_EXIT_TS, 0L)
        val existingCrashTimestamps = collectKnownCrashTimestamps(appContext)
        val nowMs = System.currentTimeMillis()
        val previousLogTail = CairnLogger.readDiskLogTail(MAX_PREVIOUS_LOG_BYTES)

        val staleSessionFile = CrashRecordStore.previousForegroundSessionFile(appContext)
        val staleSession = parseForegroundSession(staleSessionFile)
        if (staleSessionFile.isFile) {
            runCatching { staleSessionFile.delete() }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val archived = detectFromSystemExitReasons(
                context = appContext,
                lastHandledExitTs = lastHandledExitTs,
                existingCrashTimestamps = existingCrashTimestamps,
                nowMs = nowMs,
                previousLogTail = previousLogTail,
                staleSession = staleSession
            )
            if (archived != null) {
                prefs.edit().putLong(KEY_LAST_HANDLED_EXIT_TS, archived.meta.timestampMs).apply()
                return markUnpromptedOrReturn(prefs, archived)
            }
            // On Android 11+, ActivityManager.getHistoricalProcessExitReasons() is authoritative.
            // Never fall back to the heuristic foreground-session marker here, otherwise IDE
            // stops/reinstalls or recents swipes trigger false positives.
            return null
        }

        // Fallback strictly for API 24-29 (non-debug builds only, and ignored after APK reinstall/update)
        val apkUpdatedAtMs = readPackageLastUpdateTime(appContext)
        if (!BuildConfig.DEBUG &&
            staleSession != null &&
            staleSession.pid != Process.myPid() &&
            staleSession.timestampMs > lastHandledExitTs &&
            staleSession.timestampMs > apkUpdatedAtMs + 2_000L &&
            nowMs - staleSession.timestampMs <= MAX_EXIT_AGE_MS &&
            !isNearAnyTimestamp(staleSession.timestampMs, existingCrashTimestamps, DEDUP_WINDOW_MS)
        ) {
            val archived = archiveUncleanForegroundExit(
                context = appContext,
                session = staleSession,
                previousLogTail = previousLogTail
            )
            if (archived != null) {
                prefs.edit().putLong(KEY_LAST_HANDLED_EXIT_TS, staleSession.timestampMs).apply()
                return markUnpromptedOrReturn(prefs, archived)
            }
        }

        return null
    }

    @Suppress("DEPRECATION")
    private fun readPackageLastUpdateTime(context: Context): Long = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
    }.getOrDefault(0L)

    fun markPromptShown(context: Context, crashId: String) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_PROMPTED_CRASH_ID, crashId)
            .apply()
    }

    private fun markUnpromptedOrReturn(
        prefs: android.content.SharedPreferences,
        record: CrashRecordStore.SavedCrashRecord
    ): CrashRecordStore.SavedCrashRecord? {
        val lastPrompted = prefs.getString(KEY_LAST_PROMPTED_CRASH_ID, null)
        return if (lastPrompted == record.meta.crashId) null else record
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun detectFromSystemExitReasons(
        context: Context,
        lastHandledExitTs: Long,
        existingCrashTimestamps: List<Long>,
        nowMs: Long,
        previousLogTail: String,
        staleSession: StaleForegroundSession?
    ): CrashRecordStore.SavedCrashRecord? {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
        val exitInfos = runCatching {
            am.getHistoricalProcessExitReasons(context.packageName, 0, 10)
        }.getOrNull().orEmpty()
        if (exitInfos.isEmpty()) return null

        val match = exitInfos.firstOrNull { info ->
            val candidate = info.toCandidate()
            shouldCaptureExit(
                candidate = candidate,
                mainProcessName = context.packageName,
                lastHandledExitTs = lastHandledExitTs,
                existingCrashTimestamps = existingCrashTimestamps,
                nowMs = nowMs
            )
        } ?: return null

        val candidate = match.toCandidate()
        val classified = classifyExit(candidate) ?: return null

        val rawTraceBytes = readCappedTraceBytes(match)
        val parsedTrace = if (rawTraceBytes != null && rawTraceBytes.isNotEmpty()) {
            extractReadableTrace(rawTraceBytes, isNativeCrash = classified.isNativeCrash)
        } else {
            null
        }

        val detailTraceText = buildString {
            appendLine("=== System Process Exit Report ===")
            appendLine("Reason: ${classified.displayTitle} (${classified.exceptionClass})")
            appendLine("Process: ${candidate.processName} (pid=${candidate.pid})")
            appendLine("Timestamp: ${CrashDiagnosticsCollector.formatLocalTime(candidate.timestampMs)}")
            appendLine("Status/Signal: ${formatExitStatus(candidate.reason, candidate.status)}")
            appendLine("Importance: ${candidate.importance}")
            if (candidate.pssKb > 0L || candidate.rssKb > 0L) {
                appendLine("Memory: PSS=${candidate.pssKb} KB, RSS=${candidate.rssKb} KB")
            }
            if (!candidate.description.isNullOrBlank()) {
                appendLine("Description: ${LogSanitizer.sanitize(candidate.description)}")
            }
            if (staleSession != null && abs(staleSession.timestampMs - candidate.timestampMs) <= 60 * 60 * 1000L) {
                appendLine("Last Foreground Screen: ${staleSession.lastActivity}")
            }
            appendLine()
            if (parsedTrace != null && parsedTrace.readableText.isNotBlank()) {
                appendLine(parsedTrace.readableText)
            } else {
                appendLine("(System did not attach a trace/tombstone stream for this exit.)")
            }
        }

        val extraFiles = linkedMapOf<String, ByteArray>()
        if (rawTraceBytes != null && rawTraceBytes.isNotEmpty()) {
            if (parsedTrace?.isBinaryProtobuf == true) {
                extraFiles[FILE_RAW_TOMBSTONE] = rawTraceBytes
            } else if (parsedTrace != null && parsedTrace.readableText.isNotBlank()) {
                extraFiles[FILE_RAW_EXIT_TRACE] = parsedTrace.readableText.toByteArray(StandardCharsets.UTF_8)
            }
        }

        val snapshot = CrashDiagnosticsCollector.collectAbnormalExitSnapshot(
            context = context,
            eventTimestampMs = candidate.timestampMs,
            simpleName = classified.simpleName,
            exceptionClass = classified.exceptionClass,
            message = classified.summaryMessage,
            threadName = if (classified.isNativeCrash) "native" else "system",
            isMainThread = candidate.reason == REASON_ANR,
            stackTraceText = detailTraceText,
            hints = classified.hints,
            lastActiveScreenOverride = staleSession?.lastActivity
        )
        val savedDir = CrashRecordStore.save(
            context = context,
            snapshot = snapshot,
            appLogsOverride = previousLogTail.takeIf { it.isNotBlank() },
            extraFiles = extraFiles
        )
        CairnLogger.w(
            TAG,
            "Archived silent abnormal exit: ${classified.simpleName} pid=${candidate.pid} status=${candidate.status}"
        )
        return CrashRecordStore.loadRecord(savedDir)
    }

    private fun archiveUncleanForegroundExit(
        context: Context,
        session: StaleForegroundSession,
        previousLogTail: String
    ): CrashRecordStore.SavedCrashRecord? {
        val summaryMessage = "上次在前台页面「${session.lastActivity}」运行时进程突然退出且未触发 Java 崩溃处理器（可能为 Native 闪退、OOM 或系统强杀）"
        val detailTrace = buildString {
            appendLine("=== Unclean Foreground Exit Report ===")
            appendLine("Previous PID: ${session.pid}")
            appendLine("Last Foreground Screen: ${session.lastActivity}")
            appendLine("Session Start: ${CrashDiagnosticsCollector.formatLocalTime(session.timestampMs)}")
            appendLine("Recorded App Version: ${session.appVersion}")
            appendLine()
            appendLine("The previous foreground session ended abruptly without a Java uncaught exception report.")
            appendLine("Inspect app_logs.txt and logs/ for events leading up to termination.")
        }
        val hints = listOf(
            "应用在前台活跃时突然退出，未进入 Java 崩溃处理器，通常由 Native 崩溃、OOM 或系统信号终止引起。",
            "请结合 app_logs.txt 中的最后操作轨迹定位触发页面（上次页面：${session.lastActivity}）。"
        )
        val snapshot = CrashDiagnosticsCollector.collectAbnormalExitSnapshot(
            context = context,
            eventTimestampMs = session.timestampMs,
            simpleName = "UncleanForegroundExit",
            exceptionClass = "android.app.ProcessExit.UNCLEAN_FOREGROUND_EXIT",
            message = summaryMessage,
            threadName = "unknown",
            isMainThread = true,
            stackTraceText = detailTrace,
            hints = hints,
            lastActiveScreenOverride = session.lastActivity
        )
        val savedDir = CrashRecordStore.save(
            context = context,
            snapshot = snapshot,
            appLogsOverride = previousLogTail.takeIf { it.isNotBlank() }
        )
        CairnLogger.w(TAG, "Archived unclean foreground exit from pid=${session.pid} screen=${session.lastActivity}")
        return CrashRecordStore.loadRecord(savedDir)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun ApplicationExitInfo.toCandidate(): ExitCandidate = ExitCandidate(
        timestampMs = timestamp,
        pid = pid,
        processName = processName.orEmpty(),
        reason = reason,
        status = status,
        importance = importance,
        pssKb = pss,
        rssKb = rss,
        description = description
    )

    @RequiresApi(Build.VERSION_CODES.R)
    private fun readCappedTraceBytes(info: ApplicationExitInfo): ByteArray? {
        return runCatching {
            info.traceInputStream?.use { input ->
                val out = ByteArrayOutputStream(8192)
                val buf = ByteArray(8192)
                var remaining = MAX_TRACE_BYTES
                while (remaining > 0) {
                    val read = input.read(buf, 0, minOf(buf.size, remaining))
                    if (read <= 0) break
                    out.write(buf, 0, read)
                    remaining -= read
                }
                out.toByteArray()
            }
        }.getOrNull()
    }

    private fun collectKnownCrashTimestamps(context: Context): List<Long> {
        val result = ArrayList<Long>()
        val tsFile = CrashRecordStore.lastCrashTimestampFile(context)
        if (tsFile.isFile) {
            runCatching { tsFile.readText().trim().toLongOrNull() }.getOrNull()?.let(result::add)
        }
        CrashRecordStore.listCrashDirs(context).forEach { dir ->
            CrashRecordStore.loadRecord(dir)?.meta?.timestampMs?.takeIf { it > 0L }?.let(result::add)
        }
        return result
    }

    // region Pure-Kotlin testable logic

    internal fun shouldCaptureExit(
        candidate: ExitCandidate,
        mainProcessName: String,
        lastHandledExitTs: Long,
        existingCrashTimestamps: List<Long>,
        nowMs: Long
    ): Boolean {
        if (candidate.timestampMs <= 0L || candidate.timestampMs <= lastHandledExitTs) return false
        if (nowMs - candidate.timestampMs > MAX_EXIT_AGE_MS) return false
        if (candidate.processName.isNotBlank() && candidate.processName != mainProcessName) return false
        if (isNearAnyTimestamp(candidate.timestampMs, existingCrashTimestamps, DEDUP_WINDOW_MS)) return false

        return when (candidate.reason) {
            // Only capture high-confidence real crashes/ANRs. Ignore SIGKILL/SIGTERM,
            // LOW_MEMORY, USER_REQUESTED, and PACKAGE_UPDATED so IDE stop/reinstall and
            // system/recents kills never cause noisy false positives.
            REASON_CRASH_NATIVE,
            REASON_ANR,
            REASON_CRASH -> true
            REASON_SIGNALED -> candidate.status in CRASH_SIGNALS
            else -> false
        }
    }

    internal fun classifyExit(candidate: ExitCandidate): ClassifiedExit? {
        val desc = candidate.description?.let { LogSanitizer.truncate(LogSanitizer.sanitize(it), 220) }.orEmpty()
        val signalLabel = formatExitStatus(candidate.reason, candidate.status)
        return when (candidate.reason) {
            REASON_CRASH_NATIVE -> ClassifiedExit(
                simpleName = "NativeCrash",
                displayTitle = "Native 原生闪退（$signalLabel）",
                exceptionClass = "android.app.ApplicationExitInfo.REASON_CRASH_NATIVE",
                summaryMessage = buildMessage("Native 原生层崩溃（$signalLabel）", desc),
                hints = listOf(
                    "检测到 Native（C/C++ 或 JNI）层崩溃，未经过 Java 异常处理器。",
                    "重点排查原生库调用（如 QuickJS 并发关闭/线程安全、Media3 解码器或系统图形渲染）。"
                ),
                isNativeCrash = true
            )
            REASON_ANR -> ClassifiedExit(
                simpleName = "AnrExit",
                displayTitle = "应用无响应 (ANR)",
                exceptionClass = "android.app.ApplicationExitInfo.REASON_ANR",
                summaryMessage = buildMessage("主线程长时间阻塞触发系统 ANR", desc),
                hints = listOf(
                    "检测到主线程无响应（ANR），请检查 stacktrace.txt 中的主线程调用栈与锁竞争。"
                ),
                isNativeCrash = false
            )
            REASON_CRASH -> ClassifiedExit(
                simpleName = "UncapturedJavaCrash",
                displayTitle = "未进入崩溃页的异常闪退",
                exceptionClass = "android.app.ApplicationExitInfo.REASON_CRASH",
                summaryMessage = buildMessage("系统记录到应用崩溃但未能弹出崩溃报告页", desc),
                hints = listOf(
                    "该崩溃未能拉起独立崩溃页（可能由连续崩溃保护、后台启动限制或内存不足引起）。"
                ),
                isNativeCrash = false
            )
            REASON_SIGNALED -> ClassifiedExit(
                simpleName = "SignaledExit",
                displayTitle = "进程被系统信号终止（$signalLabel）",
                exceptionClass = "android.app.ApplicationExitInfo.REASON_SIGNALED",
                summaryMessage = buildMessage("进程因系统信号 $signalLabel 终止", desc),
                hints = listOf(
                    "进程在前台被异常信号终止，可结合上次运行日志与内存占用排查。"
                ),
                isNativeCrash = candidate.status in CRASH_SIGNALS
            )
            REASON_LOW_MEMORY -> ClassifiedExit(
                simpleName = "LowMemoryKill",
                displayTitle = "前台低内存被系统终止",
                exceptionClass = "android.app.ApplicationExitInfo.REASON_LOW_MEMORY",
                summaryMessage = buildMessage("进程在前台因系统内存不足（LMK）被终止，RSS=${candidate.rssKb} KB", desc),
                hints = listOf(
                    "进程在前台可见时被系统内存回收，建议排查图片缓存、大对象分配或 Native 内存增长。"
                ),
                isNativeCrash = false
            )
            REASON_EXCESSIVE_RESOURCE_USAGE -> ClassifiedExit(
                simpleName = "ExcessiveResourceKill",
                displayTitle = "资源占用过高被系统终止",
                exceptionClass = "android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE",
                summaryMessage = buildMessage("系统判定 CPU/内存资源占用过高并终止了进程", desc),
                hints = listOf(
                    "检查搜索、扫描或插件脚本是否存在死循环、频繁创建引擎或内存泄漏。"
                ),
                isNativeCrash = false
            )
            REASON_INITIALIZATION_FAILURE -> ClassifiedExit(
                simpleName = "InitFailure",
                displayTitle = "进程初始化失败",
                exceptionClass = "android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE",
                summaryMessage = buildMessage("应用进程启动初始化阶段异常退出", desc),
                hints = listOf(
                    "检查 Application.onCreate 与早期主题/日志初始化路径。"
                ),
                isNativeCrash = false
            )
            else -> null
        }
    }

    internal data class ParsedTrace(
        val readableText: String,
        val isBinaryProtobuf: Boolean
    )

    internal fun extractReadableTrace(rawBytes: ByteArray, isNativeCrash: Boolean): ParsedTrace {
        if (rawBytes.isEmpty()) return ParsedTrace("", isBinaryProtobuf = false)
        if (looksLikeUtf8Text(rawBytes)) {
            val text = LogSanitizer.sanitize(String(rawBytes, StandardCharsets.UTF_8)).trim()
            return ParsedTrace(readableText = text, isBinaryProtobuf = false)
        }

        val extractedStrings = extractProtobufReadableStrings(rawBytes)
        val summary = buildString {
            appendLine(
                if (isNativeCrash) {
                    "=== Native Tombstone (Protobuf Extracted Summary) ==="
                } else {
                    "=== Binary Exit Trace (Extracted Summary) ==="
                }
            )
            appendLine("Raw binary trace size: ${rawBytes.size} bytes (saved losslessly as $FILE_RAW_TOMBSTONE in ZIP)")
            if (extractedStrings.isEmpty()) {
                appendLine("(No printable symbols extracted from binary trace)")
            } else {
                appendLine()
                extractedStrings.forEach { appendLine(it) }
            }
        }.trim()
        return ParsedTrace(readableText = LogSanitizer.sanitize(summary), isBinaryProtobuf = true)
    }

    internal fun looksLikeUtf8Text(bytes: ByteArray): Boolean {
        val sampleLen = minOf(bytes.size, 2048)
        if (sampleLen == 0) return true
        var printable = 0
        for (i in 0 until sampleLen) {
            val b = bytes[i].toInt() and 0xFF
            if (b == 0) return false
            if (b == 0x09 || b == 0x0A || b == 0x0D || b in 0x20..0x7E || b >= 0x80) {
                printable++
            }
        }
        return printable * 100 / sampleLen >= 90
    }

    /**
     * Zero-dependency protobuf wire-format scanner that pulls human-readable ASCII/UTF-8 strings
     * (signal names, abort messages, thread names, shared library paths, native symbol names)
     * out of Android 12+ binary `Tombstone` protobuf payloads without needing protobuf runtime jars.
     */
    internal fun extractProtobufReadableStrings(bytes: ByteArray, maxItems: Int = 160): List<String> {
        val results = LinkedHashSet<String>()
        parseProtoMessage(bytes, 0, bytes.size, depth = 0, out = results, maxItems = maxItems)
        if (results.isEmpty()) {
            // Fallback printable ASCII run scan if wire framing was truncated
            scanPrintableAsciiRuns(bytes, results, maxItems)
        }
        return results.toList()
    }

    private fun parseProtoMessage(
        data: ByteArray,
        start: Int,
        end: Int,
        depth: Int,
        out: LinkedHashSet<String>,
        maxItems: Int
    ): Boolean {
        if (depth > 8 || out.size >= maxItems) return true
        var pos = start
        var validFields = 0
        while (pos < end && out.size < maxItems) {
            val tagRes = readVarint(data, pos, end) ?: return false
            val tag = tagRes.first
            pos = tagRes.second
            val fieldNumber = tag ushr 3
            val wireType = (tag and 0x7L).toInt()
            if (fieldNumber <= 0L || fieldNumber > 100_000L) return false

            when (wireType) {
                0 -> {
                    val v = readVarint(data, pos, end) ?: return false
                    pos = v.second
                    validFields++
                }
                1 -> {
                    if (pos + 8 > end) return false
                    pos += 8
                    validFields++
                }
                2 -> {
                    val lenRes = readVarint(data, pos, end) ?: return false
                    val len = lenRes.first
                    pos = lenRes.second
                    if (len < 0L || len > (end - pos).toLong()) return false
                    val sliceEnd = pos + len.toInt()
                    val sliceLen = len.toInt()
                    if (sliceLen in 3..512 && isCleanProtoString(data, pos, sliceEnd)) {
                        val str = String(data, pos, sliceLen, StandardCharsets.UTF_8).trim()
                        if (isUsefulTombstoneToken(str)) {
                            out.add(str)
                        }
                    } else if (sliceLen >= 2 && depth < 8) {
                        parseProtoMessage(data, pos, sliceEnd, depth + 1, out, maxItems)
                    }
                    pos = sliceEnd
                    validFields++
                }
                5 -> {
                    if (pos + 4 > end) return false
                    pos += 4
                    validFields++
                }
                else -> return false
            }
        }
        return validFields > 0 && pos == end
    }

    private fun readVarint(data: ByteArray, start: Int, end: Int): Pair<Long, Int>? {
        var result = 0L
        var shift = 0
        var pos = start
        while (pos < end && shift < 64) {
            val b = data[pos++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) return result to pos
            shift += 7
        }
        return null
    }

    private fun isCleanProtoString(data: ByteArray, start: Int, end: Int): Boolean {
        var lettersOrDigits = 0
        for (i in start until end) {
            val b = data[i].toInt() and 0xFF
            if (b == 0 || (b < 0x20 && b != 0x0A && b != 0x0D && b != 0x09) || b == 0x7F) {
                return false
            }
            if ((b in 'a'.code..'z'.code) || (b in 'A'.code..'Z'.code) || (b in '0'.code..'9'.code)) {
                lettersOrDigits++
            }
        }
        return lettersOrDigits >= 2
    }

    private fun isUsefulTombstoneToken(str: String): Boolean {
        if (str.length < 3) return false
        // Skip pure register names (x0..x30, sp, lr, pc) to keep summary high-signal
        if (str.length <= 4 && REGISTER_NAME_REGEX.matches(str)) return false
        return true
    }

    private fun scanPrintableAsciiRuns(bytes: ByteArray, out: LinkedHashSet<String>, maxItems: Int) {
        val sb = StringBuilder()
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            if (c in 0x20..0x7E) {
                sb.append(c.toChar())
            } else {
                if (sb.length >= 6) {
                    val token = sb.toString().trim()
                    if (isUsefulTombstoneToken(token)) {
                        out.add(token)
                        if (out.size >= maxItems) return
                    }
                }
                sb.setLength(0)
            }
        }
        if (sb.length >= 6 && out.size < maxItems) {
            val token = sb.toString().trim()
            if (isUsefulTombstoneToken(token)) out.add(token)
        }
    }

    internal fun formatExitStatus(reason: Int, status: Int): String {
        if (reason == REASON_CRASH_NATIVE || reason == REASON_SIGNALED) {
            val name = when (status) {
                4 -> "SIGILL"
                5 -> "SIGTRAP"
                6 -> "SIGABRT"
                7 -> "SIGBUS"
                8 -> "SIGFPE"
                9 -> "SIGKILL"
                11 -> "SIGSEGV"
                13 -> "SIGPIPE"
                15 -> "SIGTERM"
                31 -> "SIGSYS"
                else -> "signal=$status"
            }
            return "$name ($status)"
        }
        return "status=$status"
    }

    internal fun isNearAnyTimestamp(targetMs: Long, knownTimestamps: List<Long>, windowMs: Long): Boolean =
        knownTimestamps.any { known -> known > 0L && abs(targetMs - known) <= windowMs }

    internal fun encodeForegroundSession(pid: Int, timestampMs: Long, lastActivity: String, appVersion: String): String =
        "$pid|$timestampMs|${lastActivity.replace('|', '_')}|${appVersion.replace('|', '_')}"

    internal fun parseForegroundSession(file: File): StaleForegroundSession? {
        if (!file.isFile) return null
        val raw = runCatching { file.readText(StandardCharsets.UTF_8).trim() }.getOrNull().orEmpty()
        return parseForegroundSessionLine(raw)
    }

    internal fun parseForegroundSessionLine(raw: String): StaleForegroundSession? {
        if (raw.isBlank()) return null
        val parts = raw.split('|')
        if (parts.size < 3) return null
        val pid = parts[0].toIntOrNull() ?: return null
        val ts = parts[1].toLongOrNull() ?: return null
        val screen = parts[2].ifBlank { "unknown" }
        val version = parts.getOrNull(3).orEmpty().ifBlank { BuildConfig.VERSION_NAME }
        return StaleForegroundSession(pid = pid, timestampMs = ts, lastActivity = screen, appVersion = version)
    }

    private fun buildMessage(prefix: String, desc: String): String =
        if (desc.isBlank()) prefix else "$prefix：$desc"

    // Standard Android ApplicationExitInfo reason codes (kept as constants for JVM tests)
    internal const val REASON_EXIT_SELF = 1
    internal const val REASON_SIGNALED = 2
    internal const val REASON_LOW_MEMORY = 3
    internal const val REASON_CRASH = 4
    internal const val REASON_CRASH_NATIVE = 5
    internal const val REASON_ANR = 6
    internal const val REASON_INITIALIZATION_FAILURE = 7
    internal const val REASON_EXCESSIVE_RESOURCE_USAGE = 9

    private val CRASH_SIGNALS = setOf(4, 5, 6, 7, 8, 11, 31)
    private val REGISTER_NAME_REGEX = Regex("""^(?:[xwqr]\d{1,2}|sp|lr|pc|fp|ip|cpsr|pst|esr|far)$""", RegexOption.IGNORE_CASE)
    private const val TAG = "AbnormalExitDetector"

    // endregion
}
