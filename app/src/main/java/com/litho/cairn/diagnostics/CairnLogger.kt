package com.litho.cairn.diagnostics

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.litho.cairn.BuildConfig
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight rolling file + ring-buffer software logger with automatic Activity breadcrumbs.
 * Designed for minimal cold-start impact (zero main-thread disk I/O) and pure-JVM testability.
 */
object CairnLogger {

    enum class Level(val code: String, val androidPriority: Int) {
        D("D", Log.DEBUG),
        I("I", Log.INFO),
        W("W", Log.WARN),
        E("E", Log.ERROR)
    }

    data class LogEntry(
        val timestampMs: Long,
        val level: Level,
        val tag: String,
        val threadName: String,
        val message: String,
        val throwableSummary: String? = null
    )

    data class Breadcrumb(
        val timestampMs: Long,
        val category: String,
        val message: String
    )

    private const val DEFAULT_MAX_LOG_ENTRIES = 400
    private const val DEFAULT_MAX_BREADCRUMBS = 100
    private const val DEFAULT_MAX_FILE_BYTES = 512L * 1024L
    private const val DEFAULT_MAX_FILES = 3
    private const val ACTIVE_LOG_NAME = "cairn.log"

    private val lock = Any()
    private val diskLock = Any()
    private val logRing = ArrayDeque<LogEntry>(DEFAULT_MAX_LOG_ENTRIES)
    private val breadcrumbRing = ArrayDeque<Breadcrumb>(DEFAULT_MAX_BREADCRUMBS)
    private val pendingWrites = ConcurrentLinkedQueue<Pair<File, String>>()
    private val drainScheduled = AtomicBoolean(false)

    @Volatile
    private var logDir: File? = null

    @Volatile
    private var maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES

    @Volatile
    private var maxFiles: Int = DEFAULT_MAX_FILES

    @Volatile
    private var mirrorToAndroidLog: Boolean = true

    @Volatile
    private var initialized: Boolean = false

    @Volatile
    var lastResumedActivity: String? = null
        private set

    @Volatile
    var processStartElapsedMs: Long = System.currentTimeMillis()
        private set

    private var foregroundSessionFile: File? = null
    private var previousForegroundSessionFile: File? = null
    private var startedActivityCount: Int = 0
    private var foregroundSessionRolledOver: Boolean = false

    private val writerLock = Any()
    private var writerExecutor: ExecutorService? = null

    private class TimestampCache {
        val secFormatter = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val fullFormatter = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        var lastSecond: Long = Long.MIN_VALUE
        var lastSecondText: String = ""
    }

    private val timestampFormat = object : ThreadLocal<TimestampCache>() {
        override fun initialValue(): TimestampCache = TimestampCache()
    }

    fun init(application: Application) {
        if (initialized) return
        synchronized(lock) {
            if (initialized) return
            initialized = true
            logDir = File(application.filesDir, "logs")
            foregroundSessionFile = CrashRecordStore.foregroundSessionFile(application)
            previousForegroundSessionFile = CrashRecordStore.previousForegroundSessionFile(application)
            startedActivityCount = 0
            foregroundSessionRolledOver = false
            maxFileBytes = DEFAULT_MAX_FILE_BYTES
            maxFiles = DEFAULT_MAX_FILES
            mirrorToAndroidLog = true
            processStartElapsedMs = safeElapsedMs()
        }
        rolloverStaleForegroundSessionAsync()
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                breadcrumb("LIFECYCLE", "${activity.javaClass.simpleName}.onCreate")
            }

            override fun onActivityStarted(activity: Activity) {
                val name = activity.javaClass.simpleName
                startedActivityCount++
                if (startedActivityCount == 1) {
                    updateForegroundSessionAsync(name)
                }
                breadcrumb("LIFECYCLE", "$name.onStart")
            }

            override fun onActivityResumed(activity: Activity) {
                val name = activity.javaClass.simpleName
                val changed = lastResumedActivity != name
                lastResumedActivity = name
                if (changed) {
                    updateForegroundSessionAsync(name)
                }
                breadcrumb("LIFECYCLE", "$name.onResume")
            }

            override fun onActivityPaused(activity: Activity) {
                breadcrumb("LIFECYCLE", "${activity.javaClass.simpleName}.onPause")
            }

            override fun onActivityStopped(activity: Activity) {
                startedActivityCount = (startedActivityCount - 1).coerceAtLeast(0)
                if (startedActivityCount == 0 && !activity.isChangingConfigurations) {
                    clearForegroundSessionAsync()
                }
                breadcrumb("LIFECYCLE", "${activity.javaClass.simpleName}.onStop")
            }

            override fun onActivityDestroyed(activity: Activity) {
                breadcrumb("LIFECYCLE", "${activity.javaClass.simpleName}.onDestroy")
            }

            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        })
    }

    internal fun initForTesting(
        logDir: File,
        maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
        maxFiles: Int = DEFAULT_MAX_FILES,
        mirrorToAndroidLog: Boolean = false
    ) {
        flushBlocking(1000L)
        pendingWrites.clear()
        synchronized(lock) {
            logRing.clear()
            breadcrumbRing.clear()
            this.logDir = logDir
            this.maxFileBytes = maxFileBytes.coerceAtLeast(128L)
            this.maxFiles = maxFiles.coerceAtLeast(1)
            this.mirrorToAndroidLog = mirrorToAndroidLog
            this.lastResumedActivity = null
            this.processStartElapsedMs = 0L
            this.initialized = true
        }
    }

    internal fun resetForTesting() {
        flushBlocking(1000L)
        pendingWrites.clear()
        synchronized(lock) {
            logRing.clear()
            breadcrumbRing.clear()
            logDir = null
            maxFileBytes = DEFAULT_MAX_FILE_BYTES
            maxFiles = DEFAULT_MAX_FILES
            mirrorToAndroidLog = true
            lastResumedActivity = null
            initialized = false
        }
    }

    fun d(tag: String, message: String, throwable: Throwable? = null) =
        log(Level.D, tag, message, throwable)

    fun i(tag: String, message: String, throwable: Throwable? = null) =
        log(Level.I, tag, message, throwable)

    fun w(tag: String, message: String, throwable: Throwable? = null) =
        log(Level.W, tag, message, throwable)

    fun e(tag: String, message: String, throwable: Throwable? = null) =
        log(Level.E, tag, message, throwable)

    fun breadcrumb(category: String, message: String) {
        val sanitizedCat = category.trim().ifEmpty { "EVENT" }
        val sanitizedMsg = LogSanitizer.truncate(LogSanitizer.sanitize(message), 240)
        val crumb = Breadcrumb(
            timestampMs = System.currentTimeMillis(),
            category = sanitizedCat,
            message = sanitizedMsg
        )
        synchronized(lock) {
            if (breadcrumbRing.size >= DEFAULT_MAX_BREADCRUMBS) {
                breadcrumbRing.removeFirst()
            }
            breadcrumbRing.addLast(crumb)
        }
        val targetDir = logDir ?: return
        val diskLine = "${formatTimestamp(crumb.timestampMs)} B/$sanitizedCat: $sanitizedMsg"
        enqueueDiskWrite(targetDir, diskLine)
    }

    private fun log(level: Level, tag: String, message: String, throwable: Throwable?) {
        val sanitizedMsg = LogSanitizer.truncate(LogSanitizer.sanitize(message), 2048)
        val sanitizedTrace = throwable?.let { LogSanitizer.sanitize(renderThrowable(it)) }
        val threadName = Thread.currentThread().name
        val entry = LogEntry(
            timestampMs = System.currentTimeMillis(),
            level = level,
            tag = tag,
            threadName = threadName,
            message = sanitizedMsg,
            throwableSummary = sanitizedTrace
        )

        synchronized(lock) {
            if (logRing.size >= DEFAULT_MAX_LOG_ENTRIES) {
                logRing.removeFirst()
            }
            logRing.addLast(entry)
        }

        if (mirrorToAndroidLog) {
            val fullMsg = if (sanitizedTrace != null) "$sanitizedMsg\n$sanitizedTrace" else sanitizedMsg
            runCatching { Log.println(level.androidPriority, tag, fullMsg) }
        }

        val targetDir = logDir ?: return
        val formattedLine = formatEntryLine(entry)
        enqueueDiskWrite(targetDir, formattedLine)
    }

    fun snapshotRecentLogs(maxEntries: Int = DEFAULT_MAX_LOG_ENTRIES): List<LogEntry> {
        synchronized(lock) {
            if (logRing.isEmpty() || maxEntries <= 0) return emptyList()
            val list = logRing.toList()
            return if (list.size <= maxEntries) list else list.takeLast(maxEntries)
        }
    }

    fun snapshotBreadcrumbs(maxEntries: Int = DEFAULT_MAX_BREADCRUMBS): List<Breadcrumb> {
        synchronized(lock) {
            if (breadcrumbRing.isEmpty() || maxEntries <= 0) return emptyList()
            val list = breadcrumbRing.toList()
            return if (list.size <= maxEntries) list else list.takeLast(maxEntries)
        }
    }

    fun getLogDir(): File? = logDir

    fun getLogFiles(): List<File> {
        val dir = logDir ?: return emptyList()
        synchronized(diskLock) {
            if (!dir.isDirectory) return emptyList()
            val files = dir.listFiles { file ->
                file.isFile && file.name.startsWith("cairn") && file.name.endsWith(".log")
            } ?: return emptyList()
            return files.sortedWith(compareBy { rotationIndex(it.name) })
        }
    }

    fun getTotalLogBytes(): Long = getLogFiles().sumOf { it.length() }

    /**
     * Reads the newest tail (up to [maxBytes]) across rotated disk log files in chronological order
     * so post-mortem abnormal exit records preserve logs written before a silent native/ANR crash.
     */
    fun readDiskLogTail(maxBytes: Int = 64 * 1024): String {
        if (maxBytes <= 0) return ""
        val files = getLogFiles()
        if (files.isEmpty()) return ""
        // getLogFiles() is newest-first (`cairn.log`, `cairn.1.log`, ...); read oldest-to-newest tail.
        val chunks = ArrayList<String>()
        var remaining = maxBytes
        synchronized(diskLock) {
            for (file in files) {
                if (remaining <= 0) break
                val text = runCatching {
                    val len = file.length()
                    if (len <= 0L) return@runCatching ""
                    val bytes = file.readBytes()
                    if (bytes.size <= remaining) {
                        String(bytes, StandardCharsets.UTF_8)
                    } else {
                        String(bytes, bytes.size - remaining, remaining, StandardCharsets.UTF_8)
                            .substringAfter('\n', missingDelimiterValue = "")
                    }
                }.getOrDefault("")
                if (text.isNotEmpty()) {
                    chunks.add(text)
                    remaining -= text.toByteArray(StandardCharsets.UTF_8).size
                }
            }
        }
        return chunks.asReversed().joinToString("\n").trim()
    }

    private fun rolloverStaleForegroundSessionAsync() {
        val currentFile = foregroundSessionFile ?: return
        val prevFile = previousForegroundSessionFile ?: return
        val myPid = runCatching { Process.myPid() }.getOrDefault(-1)
        runCatching {
            getOrCreateWriterExecutor().execute {
                synchronized(diskLock) {
                    if (foregroundSessionRolledOver) return@execute
                    foregroundSessionRolledOver = true
                    if (currentFile.isFile) {
                        val parsed = AbnormalExitDetector.parseForegroundSession(currentFile)
                        if (parsed != null && parsed.pid != myPid) {
                            runCatching {
                                if (prevFile.exists()) prevFile.delete()
                                if (!currentFile.renameTo(prevFile)) {
                                    prevFile.writeText(currentFile.readText(StandardCharsets.UTF_8), StandardCharsets.UTF_8)
                                    currentFile.delete()
                                }
                            }
                        } else {
                            runCatching { currentFile.delete() }
                        }
                    }
                }
            }
        }
    }

    private fun updateForegroundSessionAsync(screenName: String) {
        val currentFile = foregroundSessionFile ?: return
        val myPid = runCatching { Process.myPid() }.getOrDefault(-1)
        val payload = AbnormalExitDetector.encodeForegroundSession(
            pid = myPid,
            timestampMs = System.currentTimeMillis(),
            lastActivity = screenName,
            appVersion = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
        )
        runCatching {
            getOrCreateWriterExecutor().execute {
                synchronized(diskLock) {
                    runCatching {
                        currentFile.parentFile?.mkdirs()
                        currentFile.writeText(payload, StandardCharsets.UTF_8)
                    }
                }
            }
        }
    }

    private fun clearForegroundSessionAsync() {
        val currentFile = foregroundSessionFile ?: return
        runCatching {
            getOrCreateWriterExecutor().execute {
                synchronized(diskLock) {
                    runCatching { if (currentFile.isFile) currentFile.delete() }
                }
            }
        }
    }

    fun clearLogs() {
        synchronized(lock) {
            logRing.clear()
            breadcrumbRing.clear()
        }
        pendingWrites.clear()
        val dir = logDir ?: return
        val action = Runnable {
            synchronized(diskLock) {
                dir.listFiles()?.forEach { file ->
                    if (file.isFile && file.name.endsWith(".log")) {
                        runCatching { file.delete() }
                    }
                }
            }
        }
        val exec = synchronized(writerLock) { writerExecutor }
        if (exec != null) {
            val latch = CountDownLatch(1)
            runCatching {
                exec.execute {
                    try {
                        pendingWrites.clear()
                        action.run()
                    } finally {
                        latch.countDown()
                    }
                }
                latch.await(1000L, TimeUnit.MILLISECONDS)
            }.onFailure { action.run() }
        } else {
            action.run()
        }
    }

    fun flushBlocking(timeoutMs: Long = 1500L) {
        val exec = synchronized(writerLock) { writerExecutor }
        if (exec == null) {
            drainPendingWrites()
            return
        }
        val latch = CountDownLatch(1)
        runCatching {
            exec.execute {
                try {
                    drainPendingWrites()
                } finally {
                    latch.countDown()
                }
            }
            latch.await(timeoutMs.coerceAtLeast(100L), TimeUnit.MILLISECONDS)
        }
    }

    fun formatTimestamp(timestampMs: Long): String {
        val cache = timestampFormat.get() ?: TimestampCache()
        if (timestampMs < 0L) {
            return cache.fullFormatter.format(Date(timestampMs))
        }
        val sec = timestampMs / 1000L
        if (sec != cache.lastSecond) {
            cache.lastSecond = sec
            cache.lastSecondText = cache.secFormatter.format(Date(sec * 1000L))
        }
        val ms = (timestampMs % 1000L).toInt()
        return buildString(23) {
            append(cache.lastSecondText)
            append('.')
            if (ms < 100) append('0')
            if (ms < 10) append('0')
            append(ms)
        }
    }

    fun formatEntryLine(entry: LogEntry): String {
        val header = "${formatTimestamp(entry.timestampMs)} ${entry.level.code}/${entry.tag} [${entry.threadName}]: ${entry.message}"
        return if (entry.throwableSummary.isNullOrBlank()) {
            header
        } else {
            "$header\n${entry.throwableSummary.trimEnd()}"
        }
    }

    private fun enqueueDiskWrite(dir: File, line: String) {
        pendingWrites.add(dir to line)
        if (drainScheduled.compareAndSet(false, true)) {
            val exec = getOrCreateWriterExecutor()
            runCatching {
                exec.execute { drainPendingWrites() }
            }.onFailure {
                drainScheduled.set(false)
            }
        }
    }

    private fun getOrCreateWriterExecutor(): ExecutorService {
        synchronized(writerLock) {
            writerExecutor?.let { if (!it.isShutdown) return it }
            return Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "cairn-logger").apply { isDaemon = true }
            }.also { writerExecutor = it }
        }
    }

    private fun drainPendingWrites() {
        try {
            while (true) {
                val first = pendingWrites.poll() ?: break
                val grouped = LinkedHashMap<File, ArrayList<String>>()
                grouped.getOrPut(first.first) { ArrayList() }.add(first.second)
                while (true) {
                    val next = pendingWrites.poll() ?: break
                    grouped.getOrPut(next.first) { ArrayList() }.add(next.second)
                }
                synchronized(diskLock) {
                    for ((dir, lines) in grouped) {
                        writeBatchToDisk(dir, lines)
                    }
                }
            }
        } finally {
            drainScheduled.set(false)
            if (pendingWrites.isNotEmpty() && drainScheduled.compareAndSet(false, true)) {
                runCatching {
                    getOrCreateWriterExecutor().execute { drainPendingWrites() }
                }.onFailure {
                    drainScheduled.set(false)
                }
            }
        }
    }

    private fun writeBatchToDisk(dir: File, lines: List<String>) {
        runCatching {
            if (!dir.exists()) dir.mkdirs()
            val activeFile = File(dir, ACTIVE_LOG_NAME)
            var currentBytes = if (activeFile.exists()) activeFile.length() else 0L
            var writer: OutputStreamWriter? = null
            try {
                for (line in lines) {
                    val lineBytes = (line.length + 1).toLong()
                    if (writer != null && currentBytes >= maxFileBytes) {
                        writer.flush()
                        writer.close()
                        writer = null
                        rotateFiles(dir)
                        currentBytes = 0L
                    } else if (writer == null && activeFile.exists() && currentBytes >= maxFileBytes) {
                        rotateFiles(dir)
                        currentBytes = 0L
                    }
                    if (writer == null) {
                        writer = OutputStreamWriter(FileOutputStream(activeFile, true), StandardCharsets.UTF_8)
                    }
                    writer.write(line)
                    writer.write("\n")
                    currentBytes += lineBytes
                }
                writer?.flush()
            } finally {
                runCatching { writer?.close() }
            }
        }
    }

    private fun rotateFiles(dir: File) {
        val keepCount = maxFiles.coerceAtLeast(1)
        val oldest = File(dir, rotatedFileName(keepCount - 1))
        if (oldest.exists()) {
            oldest.delete()
        }
        for (index in (keepCount - 2) downTo 0) {
            val src = File(dir, rotatedFileName(index))
            if (src.exists()) {
                val dst = File(dir, rotatedFileName(index + 1))
                if (dst.exists()) dst.delete()
                src.renameTo(dst)
            }
        }
    }

    private fun rotatedFileName(index: Int): String =
        if (index <= 0) ACTIVE_LOG_NAME else "cairn.$index.log"

    private fun rotationIndex(name: String): Int {
        if (name == ACTIVE_LOG_NAME) return 0
        val middle = name.removePrefix("cairn.").removeSuffix(".log")
        return middle.toIntOrNull() ?: Int.MAX_VALUE
    }

    private fun renderThrowable(throwable: Throwable): String {
        val sw = StringWriter()
        val pw = PrintWriter(sw)
        throwable.printStackTrace(pw)
        pw.flush()
        return sw.toString()
    }

    private fun safeElapsedMs(): Long = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
}
