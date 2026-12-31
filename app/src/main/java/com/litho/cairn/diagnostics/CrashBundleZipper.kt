package com.litho.cairn.diagnostics

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Packages crash records, diagnostic snapshots, and rotated software logs into a single ZIP archive
 * ordered with `CRASH_SUMMARY.md` and `crash_bundle.json` first for quick inspection.
 */
object CrashBundleZipper {

    private const val SHARE_DIR_NAME = "crash_exports"
    private const val MAX_SHARE_FILES = 3

    private val orderedCrashFiles = listOf(
        CrashRecordStore.FILE_CRASH_SUMMARY,
        CrashRecordStore.FILE_BUNDLE_JSON,
        CrashRecordStore.FILE_STACKTRACE,
        CrashRecordStore.FILE_THREADS,
        CrashRecordStore.FILE_BREADCRUMBS,
        CrashRecordStore.FILE_ENVIRONMENT,
        CrashRecordStore.FILE_APP_LOGS,
        CrashRecordStore.FILE_LOGCAT
    )

    fun buildCrashZipFileName(meta: CrashRecordStore.CrashMetadata): String {
        val cleanId = meta.crashId.replace(Regex("[^A-Za-z0-9_.-]"), "_").ifEmpty { "crash" }
        return "cairn_crash_${cleanId}.zip"
    }

    fun buildDiagnosticZipFileName(timestampMs: Long = System.currentTimeMillis()): String {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(timestampMs))
        return "cairn_diagnostics_${ts}.zip"
    }

    fun writeCrashZip(crashDir: File, logDir: File?, output: OutputStream) {
        ZipOutputStream(output).use { zos ->
            zos.setLevel(Deflater.DEFAULT_COMPRESSION)
            val addedNames = HashSet<String>()

            orderedCrashFiles.forEach { fileName ->
                val file = File(crashDir, fileName)
                if (file.isFile) {
                    writeFileEntry(zos, fileName, file)
                    addedNames.add(fileName)
                }
            }

            crashDir.listFiles()?.sortedBy { it.name }?.forEach { file ->
                if (file.isFile && file.name !in addedNames) {
                    writeFileEntry(zos, file.name, file)
                    addedNames.add(file.name)
                }
            }

            appendLogDirEntries(zos, logDir)
        }
    }

    fun writeDiagnosticZip(
        markdownReport: String,
        environmentText: String,
        breadcrumbsText: String,
        recentLogsText: String,
        logcatText: String,
        logDir: File?,
        latestCrashDir: File?,
        output: OutputStream
    ) {
        ZipOutputStream(output).use { zos ->
            zos.setLevel(Deflater.DEFAULT_COMPRESSION)
            writeTextEntry(zos, "DIAGNOSTIC_SUMMARY.md", markdownReport)
            writeTextEntry(zos, "environment.txt", environmentText)
            writeTextEntry(zos, "breadcrumbs.txt", breadcrumbsText)
            writeTextEntry(zos, "app_logs.txt", recentLogsText)
            writeTextEntry(zos, "logcat.txt", logcatText)

            if (latestCrashDir != null && latestCrashDir.isDirectory) {
                val addedCrashFiles = HashSet<String>()
                orderedCrashFiles.forEach { fileName ->
                    val crashFile = File(latestCrashDir, fileName)
                    if (crashFile.isFile) {
                        writeFileEntry(zos, "last_crash/$fileName", crashFile)
                        addedCrashFiles.add(fileName)
                    }
                }
                latestCrashDir.listFiles()?.sortedBy { it.name }?.forEach { crashFile ->
                    if (crashFile.isFile && crashFile.name !in addedCrashFiles) {
                        writeFileEntry(zos, "last_crash/${crashFile.name}", crashFile)
                        addedCrashFiles.add(crashFile.name)
                    }
                }
            }

            appendLogDirEntries(zos, logDir)
        }
    }

    fun createShareableZipFile(
        cacheDir: File,
        fileName: String,
        writer: (OutputStream) -> Unit
    ): File {
        val exportDir = File(cacheDir, SHARE_DIR_NAME).apply { mkdirs() }
        pruneShareFiles(exportDir)
        val safeName = fileName.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        val target = File(exportDir, safeName)
        FileOutputStream(target).use { fos ->
            writer(fos)
        }
        return target
    }

    private fun appendLogDirEntries(zos: ZipOutputStream, logDir: File?) {
        if (logDir == null || !logDir.isDirectory) return
        val logFiles = logDir.listFiles { file ->
            file.isFile && file.name.endsWith(".log")
        }?.sortedBy { it.name } ?: return
        logFiles.forEach { logFile ->
            writeFileEntry(zos, "logs/${logFile.name}", logFile)
        }
    }

    private fun writeTextEntry(zos: ZipOutputStream, entryName: String, content: String) {
        zos.putNextEntry(ZipEntry(entryName))
        zos.write(content.toByteArray(StandardCharsets.UTF_8))
        zos.closeEntry()
    }

    private fun writeFileEntry(zos: ZipOutputStream, entryName: String, file: File) {
        zos.putNextEntry(ZipEntry(entryName))
        BufferedInputStream(FileInputStream(file)).use { input ->
            input.copyTo(zos)
        }
        zos.closeEntry()
    }

    private fun pruneShareFiles(exportDir: File) {
        val files = exportDir.listFiles { it.isFile }
            ?.sortedByDescending { it.lastModified() }
            ?: return
        if (files.size < MAX_SHARE_FILES) return
        files.drop(MAX_SHARE_FILES - 1).forEach { stale ->
            runCatching { stale.delete() }
        }
    }
}
