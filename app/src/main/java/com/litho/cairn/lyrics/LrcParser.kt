package com.litho.cairn.lyrics

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.Inflater

data class LyricWord(
    val startMs: Long,
    val durationMs: Long,
    val text: String
) {
    val endMs: Long get() = startMs + durationMs.coerceAtLeast(1L)
}

data class LyricLine(
    val timestampMs: Long,
    val text: String,
    val translation: String? = null,
    val words: List<LyricWord> = emptyList(),
    val endTimestampMs: Long = 0L
) {
    val hasWords: Boolean get() = words.isNotEmpty()
}

data class ParsedLyrics(
    val lines: List<LyricLine> = emptyList(),
    val isSynced: Boolean = true
) {
    val isEmpty: Boolean get() = lines.isEmpty()
    val isVerbatim: Boolean get() = lines.any { it.hasWords }

    /**
     * Binary search for active line index at [positionMs].
     */
    fun findActiveIndex(positionMs: Long): Int {
        if (lines.isEmpty()) return -1
        if (!isSynced) return 0
        if (positionMs < lines.first().timestampMs) return -1

        var low = 0
        var high = lines.lastIndex
        var ans = 0
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (lines[mid].timestampMs <= positionMs) {
                ans = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return ans
    }

    /**
     * Lookahead index for lyric line transitions & scroll animations so the target line
     * finishes scaling & moving into the center right as [positionMs] reaches its timestamp.
     */
    fun findActiveIndexWithLead(positionMs: Long, leadMs: Long): Int {
        val baseIndex = findActiveIndex(positionMs)
        if (leadMs <= 0L || !isSynced || lines.isEmpty()) return baseIndex
        val nextIdx = baseIndex + 1
        if (nextIdx in lines.indices) {
            val prevTs = if (baseIndex >= 0) lines[baseIndex].timestampMs else 0L
            val nextTs = lines[nextIdx].timestampMs
            val effectiveLead = minOf(leadMs, ((nextTs - prevTs) / 2L).coerceAtLeast(0L))
            if (positionMs >= nextTs - effectiveLead) {
                return nextIdx
            }
        }
        return baseIndex
    }

    fun getActiveLine(positionMs: Long): LyricLine? {
        val index = findActiveIndex(positionMs)
        return lines.getOrNull(index)
    }
}

object LrcParser {

    private val TIME_TAG_REGEX = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")
    private val ENHANCED_WORD_TAG_REGEX = Regex("""<(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?>""")
    private val OFFSET_TAG_REGEX = Regex("""\[offset:([+-]?\d+)]""", RegexOption.IGNORE_CASE)

    // NetEase YRC: [lineStart,lineDuration](wordStart,wordDuration,0)word
    private val YRC_LINE_REGEX = Regex("""^\[(\d+),(\d+)](.+)$""")
    private val YRC_WORD_REGEX = Regex("""\((\d+),(\d+),\d+\)([^(]*)""")

    // Kugou KRC: [lineStart,lineDuration]<wordOffset,wordDuration,0>word
    private val KRC_WORD_REGEX = Regex("""<(\d+),(\d+),\d+>([^<]*)""")

    // QQ QRC: [lineStart,lineDuration]word(wordStart,wordDuration)...
    private val QRC_WORD_REGEX = Regex("""([^(]+)\((\d+),(\d+)\)""")
    private val QRC_XML_CONTENT_REGEX = Regex("""LyricContent="([^"]*)"""")

    private val KRC_XOR_KEY = byteArrayOf(
        0x40, 0x47, 0x61, 0x77, 0x5E, 0x32, 0x74, 0x47,
        0x51, 0x36, 0x31, 0x2D, 0xCE.toByte(), 0xD2.toByte(), 0x6E, 0x69
    )

    fun parse(
        rawLrc: String?,
        rawTranslation: String? = null,
        rawVerbatim: String? = null
    ): ParsedLyrics {
        val transEntries = if (!rawTranslation.isNullOrBlank()) {
            parseEntries(rawTranslation)
        } else {
            emptyList()
        }

        // 1. Try explicit verbatim payload first (yrc / qrc / krc / enhanced lrc)
        if (!rawVerbatim.isNullOrBlank()) {
            val verbatimLines = parseVerbatimLines(rawVerbatim)
            if (verbatimLines.isNotEmpty()) {
                return ParsedLyrics(
                    lines = mergeTranslations(verbatimLines, transEntries),
                    isSynced = true
                )
            }
        }

        if (rawLrc.isNullOrBlank()) return ParsedLyrics()

        // 2. Auto-detect verbatim formats embedded directly in rawLrc
        val embeddedVerbatim = parseVerbatimLines(rawLrc)
        if (embeddedVerbatim.isNotEmpty()) {
            return ParsedLyrics(
                lines = mergeTranslations(embeddedVerbatim, transEntries),
                isSynced = true
            )
        }

        // 3. Standard LRC (with optional enhanced <mm:ss.xx> tags inside lines)
        val mainEntries = parseEntries(rawLrc)
        if (mainEntries.isEmpty()) {
            val plainLines = rawLrc.lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("[") && !it.startsWith("{") }
                .mapIndexed { index, text -> LyricLine(index * 1000L, text) }
            return if (plainLines.isNotEmpty()) {
                ParsedLyrics(lines = plainLines, isSynced = false)
            } else {
                ParsedLyrics()
            }
        }

        val groupedMain = ArrayList<Pair<Long, List<String>>>()
        var currentTs: Long? = null
        var currentTexts = ArrayList<String>()
        for ((time, text) in mainEntries) {
            if (currentTs == null || time != currentTs) {
                if (currentTs != null && currentTexts.isNotEmpty()) {
                    groupedMain.add(currentTs to currentTexts.distinct())
                }
                currentTs = time
                currentTexts = ArrayList()
            }
            currentTexts.add(text)
        }
        if (currentTs != null && currentTexts.isNotEmpty()) {
            groupedMain.add(currentTs to currentTexts.distinct())
        }

        val merged = groupedMain.mapIndexed { idx, (time, texts) ->
            val rawFirst = texts.first()
            val nextStart = groupedMain.getOrNull(idx + 1)?.first ?: 0L
            val enhanced = parseEnhancedLrcWords(time, rawFirst, nextStart)
            val cleanText = if (enhanced.isNotEmpty()) {
                enhanced.joinToString("") { it.text }.trim()
            } else {
                rawFirst
            }
            val inlineTrans = if (texts.size > 1) texts.drop(1).joinToString("\n") else null
            val matchedTrans = if (transEntries.isNotEmpty()) {
                findNearestTranslation(time, transEntries) ?: inlineTrans
            } else {
                inlineTrans
            }
            val endTs = when {
                enhanced.isNotEmpty() -> enhanced.last().endMs
                nextStart > time -> nextStart
                else -> 0L
            }
            LyricLine(
                timestampMs = time,
                text = cleanText,
                translation = matchedTrans,
                words = enhanced,
                endTimestampMs = endTs
            )
        }

        return ParsedLyrics(lines = merged, isSynced = true)
    }

    /**
     * Attempts to decode raw KRC bytes (header `"krc1"` + XOR + zlib) into decrypted KRC text.
     */
    fun decodeKrcBytes(bytes: ByteArray): String? {
        if (bytes.size <= 4) return null
        val hasMagic = bytes[0] == 'k'.code.toByte() &&
            bytes[1] == 'r'.code.toByte() &&
            bytes[2] == 'c'.code.toByte() &&
            bytes[3] == '1'.code.toByte()
        if (!hasMagic) {
            val asText = String(bytes, StandardCharsets.UTF_8)
            return if (asText.contains("[") && asText.contains("<")) asText else null
        }

        val xored = ByteArray(bytes.size - 4)
        for (i in xored.indices) {
            xored[i] = (bytes[i + 4].toInt() xor KRC_XOR_KEY[i % KRC_XOR_KEY.size].toInt()).toByte()
        }
        return runCatching {
            val inflater = Inflater()
            try {
                inflater.setInput(xored)
                val out = ByteArrayOutputStream()
                val buf = ByteArray(2048)
                while (!inflater.finished()) {
                    val count = inflater.inflate(buf)
                    if (count <= 0) {
                        if (inflater.needsInput() || inflater.needsDictionary()) break
                    } else {
                        out.write(buf, 0, count)
                    }
                }
                out.toString(StandardCharsets.UTF_8.name())
            } finally {
                inflater.end()
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun parseVerbatimLines(rawInput: String): List<LyricLine> {
        val normalized = normalizeVerbatimPayload(rawInput) ?: return emptyList()

        // Try YRC: [start,dur](wStart,wDur,0)text
        val yrcLines = parseYrc(normalized)
        if (yrcLines.isNotEmpty()) return yrcLines

        // Try KRC: [start,dur]<offset,dur,0>text
        val krcLines = parseKrc(normalized)
        if (krcLines.isNotEmpty()) return krcLines

        // Try QRC: [start,dur]text(wStart,wDur)
        val qrcLines = parseQrc(normalized)
        if (qrcLines.isNotEmpty()) return qrcLines

        return emptyList()
    }

    private fun normalizeVerbatimPayload(rawInput: String): String? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null

        // Base64-wrapped KRC (common in Kugou lyric responses)
        if (!trimmed.contains('\n') && !trimmed.startsWith("[") && !trimmed.startsWith("<")) {
            val decoded = decodeBase64Flexible(trimmed)
            if (decoded != null) {
                decodeKrcBytes(decoded)?.let { return it }
                val utf8 = String(decoded, StandardCharsets.UTF_8)
                if (utf8.contains("[")) return utf8
            }
        }

        // QRC XML wrapper
        if (trimmed.contains("LyricContent=\"")) {
            val match = QRC_XML_CONTENT_REGEX.find(trimmed)
            if (match != null) {
                return unescapeXml(match.groupValues[1])
            }
        }
        return trimmed
    }

    private fun parseYrc(raw: String): List<LyricLine> {
        val out = ArrayList<LyricLine>()
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("{")) continue
            val m = YRC_LINE_REGEX.matchEntire(trimmed) ?: continue
            val lineStart = m.groupValues[1].toLongOrNull() ?: continue
            val lineDur = (m.groupValues[2].toLongOrNull() ?: 0L).coerceAtLeast(0L)
            val body = m.groupValues[3]
            val matches = YRC_WORD_REGEX.findAll(body).toList()
            if (matches.isEmpty()) continue

            val words = ArrayList<LyricWord>(matches.size)
            val textSb = StringBuilder()
            for (wm in matches) {
                val wStart = wm.groupValues[1].toLongOrNull() ?: continue
                val wDur = (wm.groupValues[2].toLongOrNull() ?: 0L).coerceAtLeast(1L)
                val wText = wm.groupValues[3]
                if (wText.isEmpty()) continue
                words.add(LyricWord(startMs = wStart, durationMs = wDur, text = wText))
                textSb.append(wText)
            }
            val cleanText = textSb.toString().trim()
            if (cleanText.isEmpty() || words.isEmpty()) continue
            out.add(
                LyricLine(
                    timestampMs = lineStart,
                    text = cleanText,
                    words = words,
                    endTimestampMs = (lineStart + lineDur).coerceAtLeast(words.last().endMs)
                )
            )
        }
        out.sortBy { it.timestampMs }
        return out
    }

    private fun parseKrc(raw: String): List<LyricLine> {
        var offsetMs = 0L
        OFFSET_TAG_REGEX.find(raw)?.let { offsetMs = it.groupValues[1].toLongOrNull() ?: 0L }

        val out = ArrayList<LyricLine>()
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val m = YRC_LINE_REGEX.matchEntire(trimmed) ?: continue
            val lineStart = ((m.groupValues[1].toLongOrNull() ?: continue) - offsetMs).coerceAtLeast(0L)
            val lineDur = (m.groupValues[2].toLongOrNull() ?: 0L).coerceAtLeast(0L)
            val body = m.groupValues[3]
            val matches = KRC_WORD_REGEX.findAll(body).toList()
            if (matches.isEmpty()) continue

            val words = ArrayList<LyricWord>(matches.size)
            val textSb = StringBuilder()
            for (wm in matches) {
                val relOffset = wm.groupValues[1].toLongOrNull() ?: continue
                val wDur = (wm.groupValues[2].toLongOrNull() ?: 0L).coerceAtLeast(1L)
                val wText = wm.groupValues[3]
                if (wText.isEmpty()) continue
                words.add(LyricWord(startMs = lineStart + relOffset, durationMs = wDur, text = wText))
                textSb.append(wText)
            }
            val cleanText = textSb.toString().trim()
            if (cleanText.isEmpty() || words.isEmpty()) continue
            out.add(
                LyricLine(
                    timestampMs = lineStart,
                    text = cleanText,
                    words = words,
                    endTimestampMs = (lineStart + lineDur).coerceAtLeast(words.last().endMs)
                )
            )
        }
        out.sortBy { it.timestampMs }
        return out
    }

    private fun parseQrc(raw: String): List<LyricLine> {
        var offsetMs = 0L
        OFFSET_TAG_REGEX.find(raw)?.let { offsetMs = it.groupValues[1].toLongOrNull() ?: 0L }

        val out = ArrayList<LyricLine>()
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val m = YRC_LINE_REGEX.matchEntire(trimmed) ?: continue
            val lineStart = ((m.groupValues[1].toLongOrNull() ?: continue) - offsetMs).coerceAtLeast(0L)
            val lineDur = (m.groupValues[2].toLongOrNull() ?: 0L).coerceAtLeast(0L)
            val body = m.groupValues[3]
            val matches = QRC_WORD_REGEX.findAll(body).toList()
            if (matches.isEmpty()) continue

            val words = ArrayList<LyricWord>(matches.size)
            val textSb = StringBuilder()
            for (wm in matches) {
                val wText = wm.groupValues[1]
                val wStart = ((wm.groupValues[2].toLongOrNull() ?: continue) - offsetMs).coerceAtLeast(0L)
                val wDur = (wm.groupValues[3].toLongOrNull() ?: 0L).coerceAtLeast(1L)
                if (wText.isEmpty()) continue
                words.add(LyricWord(startMs = wStart, durationMs = wDur, text = wText))
                textSb.append(wText)
            }
            val cleanText = textSb.toString().trim()
            if (cleanText.isEmpty() || words.isEmpty()) continue
            out.add(
                LyricLine(
                    timestampMs = lineStart,
                    text = cleanText,
                    words = words,
                    endTimestampMs = (lineStart + lineDur).coerceAtLeast(words.last().endMs)
                )
            )
        }
        out.sortBy { it.timestampMs }
        return out
    }

    private fun decodeBase64Flexible(input: String): ByteArray? {
        val clean = input.filterNot { it.isWhitespace() }
        if (clean.length < 4 || clean.length % 4 != 0) return null
        val out = ByteArrayOutputStream((clean.length * 3) / 4)
        var acc = 0
        var bits = 0
        for (ch in clean) {
            if (ch == '=') break
            val v = when (ch) {
                in 'A'..'Z' -> ch.code - 'A'.code
                in 'a'..'z' -> ch.code - 'a'.code + 26
                in '0'..'9' -> ch.code - '0'.code + 52
                '+', '-' -> 62
                '/', '_' -> 63
                else -> return null
            }
            acc = (acc shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((acc ushr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }

    private fun parseEnhancedLrcWords(
        lineStartMs: Long,
        rawLineText: String,
        nextLineStartMs: Long
    ): List<LyricWord> {
        val tagMatches = ENHANCED_WORD_TAG_REGEX.findAll(rawLineText).toList()
        if (tagMatches.isEmpty()) return emptyList()

        val rawSegments = ArrayList<Pair<Long, String>>(tagMatches.size + 1)
        if (tagMatches.first().range.first > 0) {
            val prefixText = rawLineText.substring(0, tagMatches.first().range.first)
            if (prefixText.isNotEmpty()) {
                rawSegments.add(lineStartMs to prefixText)
            }
        }
        for (i in tagMatches.indices) {
            val match = tagMatches[i]
            val ts = parseTimeTagMillis(
                match.groupValues[1],
                match.groupValues[2],
                match.groupValues.getOrNull(3).orEmpty()
            )
            val textStart = match.range.last + 1
            val textEnd = if (i + 1 < tagMatches.size) tagMatches[i + 1].range.first else rawLineText.length
            val segText = rawLineText.substring(textStart, textEnd)
            rawSegments.add(ts to segText)
        }

        val words = ArrayList<LyricWord>(rawSegments.size)
        for (i in rawSegments.indices) {
            val (startMs, text) = rawSegments[i]
            if (text.isEmpty()) continue
            val endMs = rawSegments.getOrNull(i + 1)?.first
                ?: nextLineStartMs.takeIf { it > startMs }
                ?: (startMs + 450L)
            val dur = (endMs - startMs).coerceAtLeast(80L)
            words.add(LyricWord(startMs = startMs, durationMs = dur, text = text))
        }
        return words
    }

    private fun mergeTranslations(
        lines: List<LyricLine>,
        transEntries: List<Pair<Long, String>>
    ): List<LyricLine> {
        if (transEntries.isEmpty()) return lines
        return lines.map { line ->
            val matched = findNearestTranslation(line.timestampMs, transEntries)
            if (matched != null) line.copy(translation = matched) else line
        }
    }

    private fun findNearestTranslation(
        timestampMs: Long,
        transEntries: List<Pair<Long, String>>
    ): String? {
        return transEntries.minByOrNull { kotlin.math.abs(it.first - timestampMs) }
            ?.takeIf { kotlin.math.abs(it.first - timestampMs) <= 600L }
            ?.second
    }

    private fun unescapeXml(value: String): String {
        return value
            .replace("&apos;", "'")
            .replace("&quot;", "\"")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
            .replace("&#10;", "\n")
            .replace("&#13;", "")
    }

    private fun parseEntries(raw: String): List<Pair<Long, String>> {
        var offsetMs = 0L
        OFFSET_TAG_REGEX.find(raw)?.let { match ->
            offsetMs = match.groupValues[1].toLongOrNull() ?: 0L
        }

        val entries = ArrayList<Pair<Long, String>>()
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue

            val matches = TIME_TAG_REGEX.findAll(trimmed).toList()
            if (matches.isEmpty()) continue

            val text = trimmed.substring(matches.last().range.last + 1).trim()
            if (text.isEmpty()) continue

            for (match in matches) {
                val baseMs = parseTimeTagMillis(
                    match.groupValues[1],
                    match.groupValues[2],
                    match.groupValues.getOrNull(3).orEmpty()
                )
                val timestamp = (baseMs - offsetMs).coerceAtLeast(0L)
                entries.add(timestamp to text)
            }
        }

        entries.sortBy { it.first }
        return entries
    }

    private fun parseTimeTagMillis(minRaw: String, secRaw: String, fracRaw: String): Long {
        val minutes = minRaw.toLongOrNull() ?: 0L
        val seconds = secRaw.toLongOrNull() ?: 0L
        val millis = when (fracRaw.length) {
            0 -> 0L
            1 -> (fracRaw.toLongOrNull() ?: 0L) * 100L
            2 -> (fracRaw.toLongOrNull() ?: 0L) * 10L
            else -> fracRaw.take(3).toLongOrNull() ?: 0L
        }
        return minutes * 60_000L + seconds * 1_000L + millis
    }
}
