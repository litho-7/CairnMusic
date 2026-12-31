package com.litho.cairn.diagnostics

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Process
import com.litho.cairn.ui.crash.CrashReportActivity
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * Global uncaught exception interceptor that flushes software logs, captures comprehensive
 * crash diagnostics, persists them to internal storage, and launches [CrashReportActivity]
 * in an isolated `:crash` process.
 */
object CairnCrashHandler {

    private const val CRASH_PROCESS_SUFFIX = ":crash"
    private const val CRASH_LOOP_WINDOW_MS = 2500L

    private val installed = AtomicBoolean(false)
    private val handlingCrash = AtomicBoolean(false)
    private var previousHandler: Thread.UncaughtExceptionHandler? = null

    fun isCrashProcess(context: Context): Boolean =
        CrashDiagnosticsCollector.currentProcessName(context).endsWith(CRASH_PROCESS_SUFFIX)

    fun install(application: Application) {
        if (isCrashProcess(application)) return
        if (!installed.compareAndSet(false, true)) return

        previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            handleUncaughtException(application, thread, throwable)
        }
    }

    private fun handleUncaughtException(
        application: Application,
        thread: Thread,
        throwable: Throwable
    ) {
        if (!handlingCrash.compareAndSet(false, true)) {
            previousHandler?.uncaughtException(thread, throwable)
            return
        }

        if (isWithinCrashLoopWindow(application)) {
            previousHandler?.uncaughtException(thread, throwable)
            return
        }

        try {
            recordLastCrashTimestamp(application)
            runCatching { CrashRecordStore.foregroundSessionFile(application).delete() }
            CairnLogger.e("CrashHandler", "Uncaught exception on thread ${thread.name}", throwable)
            CairnLogger.flushBlocking(1500L)

            val snapshot = CrashDiagnosticsCollector.collectCrashSnapshot(application, thread, throwable)
            val savedDir = CrashRecordStore.save(application, snapshot)

            val intent = Intent(application, CrashReportActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION
                )
                putExtra(CrashReportActivity.EXTRA_CRASH_DIR, savedDir.absolutePath)
                putExtra(CrashReportActivity.EXTRA_SKIP_DYNAMIC_THEME, snapshot.analysis.isThemeRelated)
            }
            application.startActivity(intent)
        } catch (captureError: Throwable) {
            runCatching {
                CairnLogger.e("CrashHandler", "Failed while capturing crash diagnostics", captureError)
                CairnLogger.flushBlocking(500L)
            }
            previousHandler?.uncaughtException(thread, throwable)
            return
        }

        Process.killProcess(Process.myPid())
        exitProcess(10)
    }

    private fun isWithinCrashLoopWindow(context: Context): Boolean {
        val tsFile = CrashRecordStore.lastCrashTimestampFile(context)
        if (!tsFile.isFile) return false
        val lastTs = runCatching { tsFile.readText().trim().toLongOrNull() }.getOrNull() ?: return false
        val delta = System.currentTimeMillis() - lastTs
        return delta in 0L until CRASH_LOOP_WINDOW_MS
    }

    private fun recordLastCrashTimestamp(context: Context) {
        runCatching {
            CrashRecordStore.lastCrashTimestampFile(context).writeText(System.currentTimeMillis().toString())
        }
    }
}
