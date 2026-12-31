package com.litho.cairn.diagnostics

import android.content.Context
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.Properties

/**
 * Persists crash diagnostic bundles under `filesDir/crashes/<crashId>/` with bounded retention.
 */
object CrashRecordStore {

    private const val CRASHES_DIR_NAME = "crashes"
    private const val LAST_CRASH_TS_FILE = ".last_crash_ts"
    private const val FOREGROUND_SESSION_FILE = ".fg_session"
    private const val PREV_FOREGROUND_SESSION_FILE = ".fg_session.prev"
    private const val META_FILE = "crash_meta.properties"
    private const val MAX_RETAINED_CRASHES = 10

    const val FILE_CRASH_SUMMARY = "CRASH_SUMMARY.md"
    const val FILE_BUNDLE_JSON = "crash_bundle.json"
    const val FILE_STACKTRACE = "stacktrace.txt"
    const val FILE_THREADS = "threads.txt"
    const val FILE_BREADCRUMBS = "breadcrumbs.txt"
    const val FILE_ENVIRONMENT = "environment.txt"
    const val FILE_APP_LOGS = "app_logs.txt"
    const val FILE_LOGCAT = "logcat.txt"

    data class CrashMetadata(
        val crashId: String,
        val timestampMs: Long,
        val timestampIso: String,
        val localTimeDisplay: String,
        val exceptionClass: String,
        val simpleName: String,
        val message: String,
        val rootCauseClass: String,
        val rootCauseMessage: String,
        val threadName: String,
        val isMainThread: Boolean,
        val topAppFrame: String,
        val probableSourcePath: String,
        val appVersion: String,
        val flavor: String,
        val gitCommit: String,
        val fingerprint: String,
        val isThemeRelated: Boolean
    )

    data class SavedCrashRecord(
        val dir: File,
        val meta: CrashMetadata,
        val summary: String,
        val stacktrace: String,
        val breadcrumbs: String,
        val environment: String,
        val appLogs: String
    )

    fun crashesRootDir(context: Context): File =
        File(context.filesDir, CRASHES_DIR_NAME).apply { mkdirs() }

    fun lastCrashTimestampFile(context: Context): File =
        File(crashesRootDir(context), LAST_CRASH_TS_FILE)

    fun foregroundSessionFile(context: Context): File =
        File(crashesRootDir(context), FOREGROUND_SESSION_FILE)

    fun previousForegroundSessionFile(context: Context): File =
        File(crashesRootDir(context), PREV_FOREGROUND_SESSION_FILE)

    fun save(
        context: Context,
        snapshot: CrashDiagnosticsCollector.CrashSnapshot,
        appLogsOverride: String? = null,
        extraFiles: Map<String, ByteArray> = emptyMap()
    ): File {
        val root = crashesRootDir(context)
        val dir = File(root, snapshot.crashId).apply { mkdirs() }

        val topFrame = snapshot.analysis.appFrames.firstOrNull()
        val props = Properties().apply {
            setProperty("crashId", snapshot.crashId)
            setProperty("timestampMs", snapshot.timestampMs.toString())
            setProperty("timestampIso", snapshot.timestampIso)
            setProperty("localTimeDisplay", snapshot.localTimeDisplay)
            setProperty("exceptionClass", snapshot.analysis.exceptionClass)
            setProperty("simpleName", snapshot.analysis.simpleName)
            setProperty("message", snapshot.analysis.message.orEmpty())
            setProperty("rootCauseClass", snapshot.analysis.rootCauseClass)
            setProperty("rootCauseMessage", snapshot.analysis.rootCauseMessage.orEmpty())
            setProperty("threadName", snapshot.threadName)
            setProperty("isMainThread", snapshot.isMainThread.toString())
            setProperty("topAppFrame", topFrame?.formattedSymbol().orEmpty())
            setProperty("probableSourcePath", topFrame?.formattedLocation().orEmpty())
            setProperty(
                "appVersion",
                "${snapshot.appInfo["versionName"].orEmpty()} (${snapshot.appInfo["versionCode"].orEmpty()})"
            )
            setProperty("flavor", snapshot.appInfo["flavor"].orEmpty())
            setProperty("gitCommit", snapshot.appInfo["gitCommit"].orEmpty())
            setProperty("fingerprint", snapshot.analysis.fingerprint)
            setProperty("isThemeRelated", snapshot.analysis.isThemeRelated.toString())
        }
        OutputStreamWriter(FileOutputStream(File(dir, META_FILE)), StandardCharsets.UTF_8).use { writer ->
            props.store(writer, "CairnMusic Crash Metadata")
        }

        val summaryMd = CrashReportFormatter.formatCrashSummary(snapshot)
        val bundleJson = CrashReportFormatter.formatBundleJson(snapshot)
        val envText = CrashReportFormatter.formatEnvironmentText(
            snapshot.appInfo,
            snapshot.deviceInfo,
            snapshot.memoryAndStorage,
            snapshot.appState,
            snapshot.exitReasons
        )
        val breadcrumbsText = CrashReportFormatter.formatBreadcrumbsText(snapshot.breadcrumbs)
        val logsText = appLogsOverride?.takeIf { it.isNotBlank() }
            ?: CrashReportFormatter.formatLogsText(snapshot.recentLogs)

        File(dir, FILE_CRASH_SUMMARY).writeText(summaryMd, StandardCharsets.UTF_8)
        File(dir, FILE_BUNDLE_JSON).writeText(bundleJson, StandardCharsets.UTF_8)
        File(dir, FILE_STACKTRACE).writeText(snapshot.analysis.fullStackTrace, StandardCharsets.UTF_8)
        File(dir, FILE_THREADS).writeText(snapshot.allThreadsDump, StandardCharsets.UTF_8)
        File(dir, FILE_BREADCRUMBS).writeText(breadcrumbsText, StandardCharsets.UTF_8)
        File(dir, FILE_ENVIRONMENT).writeText(envText, StandardCharsets.UTF_8)
        File(dir, FILE_APP_LOGS).writeText(logsText, StandardCharsets.UTF_8)
        File(dir, FILE_LOGCAT).writeText(snapshot.logcatTail, StandardCharsets.UTF_8)
        extraFiles.forEach { (name, bytes) ->
            val safeName = name.replace(Regex("[^A-Za-z0-9_.-]"), "_")
            if (safeName.isNotEmpty() && bytes.isNotEmpty()) {
                runCatching { File(dir, safeName).writeBytes(bytes) }
            }
        }

        pruneOldCrashes(root)
        return dir
    }

    fun listCrashDirs(context: Context): List<File> {
        val root = File(context.filesDir, CRASHES_DIR_NAME)
        if (!root.isDirectory) return emptyList()
        val dirs = root.listFiles { file ->
            file.isDirectory && File(file, META_FILE).isFile
        } ?: return emptyList()
        return dirs.sortedByDescending { it.lastModified() }
    }

    fun getLatestCrashDir(context: Context): File? = listCrashDirs(context).firstOrNull()

    fun loadRecord(dir: File): SavedCrashRecord? {
        val metaFile = File(dir, META_FILE)
        if (!metaFile.isFile) return null
        val props = Properties()
        runCatching {
            InputStreamReader(FileInputStream(metaFile), StandardCharsets.UTF_8).use { reader ->
                props.load(reader)
            }
        }.onFailure { return null }

        val meta = CrashMetadata(
            crashId = props.getProperty("crashId", dir.name),
            timestampMs = props.getProperty("timestampMs", "0").toLongOrNull() ?: 0L,
            timestampIso = props.getProperty("timestampIso", ""),
            localTimeDisplay = props.getProperty("localTimeDisplay", ""),
            exceptionClass = props.getProperty("exceptionClass", "Throwable"),
            simpleName = props.getProperty("simpleName", "Throwable"),
            message = props.getProperty("message", ""),
            rootCauseClass = props.getProperty("rootCauseClass", ""),
            rootCauseMessage = props.getProperty("rootCauseMessage", ""),
            threadName = props.getProperty("threadName", "unknown"),
            isMainThread = props.getProperty("isMainThread", "false").toBoolean(),
            topAppFrame = props.getProperty("topAppFrame", ""),
            probableSourcePath = props.getProperty("probableSourcePath", ""),
            appVersion = props.getProperty("appVersion", ""),
            flavor = props.getProperty("flavor", ""),
            gitCommit = props.getProperty("gitCommit", "unknown"),
            fingerprint = props.getProperty("fingerprint", ""),
            isThemeRelated = props.getProperty("isThemeRelated", "false").toBoolean()
        )

        val summaryText = readFileOrEmpty(File(dir, FILE_CRASH_SUMMARY))
            .ifEmpty { readFileOrEmpty(File(dir, "AGENT_CRASH_REPORT.md")) }

        return SavedCrashRecord(
            dir = dir,
            meta = meta,
            summary = summaryText,
            stacktrace = readFileOrEmpty(File(dir, FILE_STACKTRACE)),
            breadcrumbs = readFileOrEmpty(File(dir, FILE_BREADCRUMBS)),
            environment = readFileOrEmpty(File(dir, FILE_ENVIRONMENT)),
            appLogs = readFileOrEmpty(File(dir, FILE_APP_LOGS))
        )
    }

    fun clearAll(context: Context) {
        val root = File(context.filesDir, CRASHES_DIR_NAME)
        if (!root.isDirectory) return
        root.listFiles()?.forEach { child ->
            runCatching {
                if (child.isDirectory) child.deleteRecursively() else child.delete()
            }
        }
    }

    private fun readFileOrEmpty(file: File): String =
        if (file.isFile) runCatching { file.readText(StandardCharsets.UTF_8) }.getOrDefault("") else ""

    private fun pruneOldCrashes(root: File) {
        val dirs = root.listFiles { it.isDirectory }
            ?.sortedByDescending { it.lastModified() }
            ?: return
        if (dirs.size <= MAX_RETAINED_CRASHES) return
        dirs.drop(MAX_RETAINED_CRASHES).forEach { stale ->
            runCatching { stale.deleteRecursively() }
        }
    }
}
