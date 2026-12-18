package com.litho.cairn.diagnostics

/**
 * Formats crash & diagnostic snapshots into:
 * 1) `CRASH_SUMMARY.md` / `DIAGNOSTIC_SUMMARY.md` — concise Markdown overview & file manifest.
 * 2) `crash_bundle.json` — structured machine-readable diagnostics via [DiagnosticJsonWriter].
 * 3) Human-readable plain text files (`environment.txt`, `breadcrumbs.txt`, `app_logs.txt`).
 */
object CrashReportFormatter {

    fun formatCrashSummary(snapshot: CrashDiagnosticsCollector.CrashSnapshot): String {
        val a = snapshot.analysis
        val sb = StringBuilder(4096)

        sb.append("# CairnMusic Crash Summary\n\n")

        sb.append("## Overview\n\n")
        sb.append("| Field | Value |\n")
        sb.append("| --- | --- |\n")
        sb.append("| Crash ID | `").append(snapshot.crashId).append("` |\n")
        sb.append("| Fingerprint | `").append(a.fingerprint).append("` |\n")
        sb.append("| Time (UTC) | `").append(snapshot.timestampIso).append("` |\n")
        sb.append("| Time (Local) | `").append(snapshot.localTimeDisplay).append("` |\n")
        val versionSummary = buildString {
            append(snapshot.appInfo["versionName"] ?: "?")
            append(" (code ").append(snapshot.appInfo["versionCode"] ?: "?").append(")")
            append(" / flavor=").append(snapshot.appInfo["flavor"] ?: "?")
            append(" / buildType=").append(snapshot.appInfo["buildType"] ?: "?")
            append(" / commit=").append(snapshot.appInfo["gitCommit"] ?: "unknown")
        }
        sb.append("| App / Build | `").append(escapeTable(versionSummary)).append("` |\n")
        sb.append("| Primary Exception | `").append(escapeTable(a.exceptionClass)).append("` |\n")
        sb.append("| Exception Message | ").append(escapeTable(a.message ?: "(none)")).append(" |\n")
        sb.append("| Root Cause | `").append(escapeTable(a.rootCauseClass)).append("`: ")
            .append(escapeTable(a.rootCauseMessage ?: "(none)")).append(" |\n")
        sb.append("| Crashing Thread | `").append(escapeTable(snapshot.threadName)).append("` (id=")
            .append(snapshot.threadId).append(", main=").append(snapshot.isMainThread).append(") |\n")
        sb.append("| Last Active Screen | `").append(escapeTable(snapshot.appState["lastResumedActivity"] ?: "none")).append("` |\n")
        sb.append("| Theme Engine Related | `").append(a.isThemeRelated).append("` |\n")
        val memPressure = "${snapshot.memoryAndStorage["jvmUsedMb"] ?: "?"} / ${snapshot.memoryAndStorage["jvmMaxMb"] ?: "?"} (${snapshot.memoryAndStorage["jvmHeapUtilizationPct"] ?: "?"}), lowMem=${snapshot.memoryAndStorage["systemLowMemory"] ?: "?"}"
        sb.append("| Memory Pressure | `").append(escapeTable(memPressure)).append("` |\n\n")

        if (a.causeChain.size > 1) {
            sb.append("## Causal Chain\n\n")
            a.causeChain.forEach { node ->
                val prefix = if (node.isSuppressed) "Suppressed" else if (node.index == 0) "Outer" else "Caused by"
                sb.append("- **").append(prefix).append("**: `").append(node.exceptionClass).append("`")
                if (!node.message.isNullOrBlank()) {
                    sb.append(" — ").append(node.message)
                }
                if (!node.topFrame.isNullOrBlank()) {
                    sb.append(" (at `").append(node.topFrame).append("`)")
                }
                sb.append('\n')
            }
            sb.append('\n')
        }

        if (a.appFrames.isNotEmpty()) {
            sb.append("## App Stack Frames\n\n")
            a.appFrames.take(15).forEachIndexed { idx, frame ->
                sb.append(idx + 1).append(". `").append(frame.formattedLocation()).append("` — `")
                    .append(frame.formattedSymbol()).append("`\n")
            }
            sb.append('\n')
        }

        if (a.hints.isNotEmpty()) {
            sb.append("## Diagnostic Notes\n\n")
            a.hints.forEach { hint ->
                sb.append("- ").append(hint).append('\n')
            }
            sb.append('\n')
        }

        sb.append("## Included Files\n\n")
        sb.append("- `CRASH_SUMMARY.md` — Concise crash summary (this file)\n")
        sb.append("- `crash_bundle.json` — Structured crash, stack, breadcrumbs, logs, and runtime state JSON\n")
        sb.append("- `stacktrace.txt` — Full sanitized exception stack trace\n")
        sb.append("- `threads.txt` — All JVM thread stack dumps\n")
        sb.append("- `breadcrumbs.txt` — Activity lifecycle and event breadcrumbs\n")
        sb.append("- `environment.txt` — Device, memory, storage, and app state\n")
        sb.append("- `app_logs.txt` — Recent in-memory software logs\n")
        sb.append("- `logcat.txt` — System logcat tail\n")
        sb.append("- `logs/` — Rotated software log files (`cairn*.log`)\n")

        return sb.toString()
    }

    fun formatDiagnosticSummary(
        snapshot: CrashDiagnosticsCollector.DiagnosticSnapshot,
        latestCrashSummary: String?
    ): String {
        val sb = StringBuilder(2048)
        sb.append("# CairnMusic Diagnostic Summary\n\n")
        sb.append("- Time (UTC): `").append(snapshot.timestampIso).append("`\n")
        sb.append("- Time (Local): `").append(snapshot.localTimeDisplay).append("`\n")
        sb.append("- App: `").append(snapshot.appInfo["versionName"] ?: "?")
            .append("` / flavor=`").append(snapshot.appInfo["flavor"] ?: "?")
            .append("` / commit=`").append(snapshot.appInfo["gitCommit"] ?: "unknown").append("`\n")
        sb.append("- Last Active Screen: `").append(snapshot.appState["lastResumedActivity"] ?: "none").append("`\n")
        sb.append("- Memory: `").append(snapshot.memoryAndStorage["jvmUsedMb"] ?: "?")
            .append(" / ").append(snapshot.memoryAndStorage["jvmMaxMb"] ?: "?").append("`\n\n")

        if (!latestCrashSummary.isNullOrBlank()) {
            sb.append("## Latest Saved Crash\n\n")
            sb.append(latestCrashSummary).append("\n\n")
        }

        sb.append("## Included Files\n\n")
        sb.append("- `DIAGNOSTIC_SUMMARY.md` — Diagnostic overview (this file)\n")
        sb.append("- `environment.txt` — Device, memory, storage, and app state\n")
        sb.append("- `breadcrumbs.txt` — Recent lifecycle and event breadcrumbs\n")
        sb.append("- `app_logs.txt` — Recent in-memory software logs\n")
        sb.append("- `logcat.txt` — System logcat tail\n")
        sb.append("- `logs/` — Rotated software log files (`cairn*.log`)\n")
        if (!latestCrashSummary.isNullOrBlank()) {
            sb.append("- `last_crash/` — Full bundle from the latest recorded crash\n")
        }
        return sb.toString()
    }

    fun formatBundleJson(snapshot: CrashDiagnosticsCollector.CrashSnapshot): String {
        val a = snapshot.analysis
        return DiagnosticJsonWriter().buildObject {
            field("schemaVersion", 1)
            field("crashId", snapshot.crashId)
            field("timestampMs", snapshot.timestampMs)
            field("timestampIso", snapshot.timestampIso)
            field("localTimeDisplay", snapshot.localTimeDisplay)
            field("fingerprint", a.fingerprint)
            field("isThemeRelated", a.isThemeRelated)

            obj("exception") {
                field("class", a.exceptionClass)
                field("simpleName", a.simpleName)
                field("message", a.message)
                field("rootCauseClass", a.rootCauseClass)
                field("rootCauseSimpleName", a.rootCauseSimpleName)
                field("rootCauseMessage", a.rootCauseMessage)
                array("causeChain") {
                    a.causeChain.forEach { node ->
                        obj {
                            field("index", node.index)
                            field("class", node.exceptionClass)
                            field("message", node.message)
                            field("topFrame", node.topFrame)
                            field("suppressed", node.isSuppressed)
                        }
                    }
                }
                array("appFrames") {
                    a.appFrames.forEach { frame ->
                        obj {
                            field("className", frame.className)
                            field("methodName", frame.methodName)
                            field("fileName", frame.fileName)
                            field("lineNumber", frame.lineNumber)
                            field("probableSourcePath", frame.probableSourcePath)
                        }
                    }
                }
                stringList("hints", a.hints)
                field("fullStackTrace", a.fullStackTrace)
            }

            obj("crashingThread") {
                field("name", snapshot.threadName)
                field("id", snapshot.threadId)
                field("state", snapshot.threadState)
                field("isMainThread", snapshot.isMainThread)
            }

            stringMap("appInfo", snapshot.appInfo)
            stringMap("deviceInfo", snapshot.deviceInfo)
            stringMap("memoryAndStorage", snapshot.memoryAndStorage)
            stringMap("appState", snapshot.appState)
            stringList("historicalExitReasons", snapshot.exitReasons)

            array("breadcrumbs") {
                snapshot.breadcrumbs.forEach { crumb ->
                    obj {
                        field("timestampMs", crumb.timestampMs)
                        field("time", CairnLogger.formatTimestamp(crumb.timestampMs))
                        field("category", crumb.category)
                        field("message", crumb.message)
                    }
                }
            }

            array("recentLogs") {
                snapshot.recentLogs.forEach { entry ->
                    obj {
                        field("timestampMs", entry.timestampMs)
                        field("time", CairnLogger.formatTimestamp(entry.timestampMs))
                        field("level", entry.level.code)
                        field("tag", entry.tag)
                        field("thread", entry.threadName)
                        field("message", entry.message)
                        field("throwable", entry.throwableSummary)
                    }
                }
            }
        }
    }

    fun formatEnvironmentText(
        appInfo: Map<String, String>,
        deviceInfo: Map<String, String>,
        memoryAndStorage: Map<String, String>,
        appState: Map<String, String>,
        exitReasons: List<String>
    ): String {
        val sb = StringBuilder(2048)
        appendTextSection(sb, "App & Build", appInfo)
        appendTextSection(sb, "Device & OS", deviceInfo)
        appendTextSection(sb, "Memory & Storage", memoryAndStorage)
        appendTextSection(sb, "App State", appState)
        if (exitReasons.isNotEmpty()) {
            sb.append("[Historical Process Exit Reasons]\n")
            exitReasons.forEach { sb.append("- ").append(it).append('\n') }
            sb.append('\n')
        }
        return sb.toString()
    }

    fun formatBreadcrumbsText(breadcrumbs: List<CairnLogger.Breadcrumb>): String {
        if (breadcrumbs.isEmpty()) return "(No breadcrumbs recorded)\n"
        val sb = StringBuilder(breadcrumbs.size * 64)
        breadcrumbs.forEach { crumb ->
            sb.append(CairnLogger.formatTimestamp(crumb.timestampMs))
                .append(" [").append(crumb.category).append("] ")
                .append(crumb.message).append('\n')
        }
        return sb.toString()
    }

    fun formatLogsText(logs: List<CairnLogger.LogEntry>): String {
        if (logs.isEmpty()) return "(No software logs recorded)\n"
        val sb = StringBuilder(logs.size * 96)
        logs.forEach { entry ->
            sb.append(CairnLogger.formatEntryLine(entry)).append('\n')
        }
        return sb.toString()
    }

    private fun appendTextSection(sb: StringBuilder, title: String, map: Map<String, String>) {
        sb.append('[').append(title).append("]\n")
        map.forEach { (k, v) ->
            sb.append(k).append(" = ").append(v).append('\n')
        }
        sb.append('\n')
    }

    private fun escapeTable(raw: String): String =
        raw.replace("|", "\\|").replace("\r", " ").replace("\n", " ")
}
