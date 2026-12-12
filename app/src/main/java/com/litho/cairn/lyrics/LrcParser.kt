package com.litho.cairn.lyrics

data class LyricLine(
    val timestampMs: Long,
    val text: String,
    val translation: String? = null
)

data class ParsedLyrics(
    val lines: List<LyricLine> = emptyList(),
    val isSynced: Boolean = true
) {
    val isEmpty: Boolean get() = lines.isEmpty()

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

    fun getActiveLine(positionMs: Long): LyricLine? {
        val index = findActiveIndex(positionMs)
        return lines.getOrNull(index)
    }
}

object LrcParser {

    private val TIME_TAG_REGEX = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")
    private val OFFSET_TAG_REGEX = Regex("""\[offset:([+-]?\d+)]""", RegexOption.IGNORE_CASE)

    fun parse(rawLrc: String?, rawTranslation: String? = null): ParsedLyrics {
        if (rawLrc.isNullOrBlank()) return ParsedLyrics()

        val mainEntries = parseEntries(rawLrc)
        if (mainEntries.isEmpty()) {
            val plainLines = rawLrc.lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("[") }
                .mapIndexed { index, text -> LyricLine(index * 1000L, text) }
            return if (plainLines.isNotEmpty()) {
                ParsedLyrics(lines = plainLines, isSynced = false)
            } else {
                ParsedLyrics()
            }
        }

        val transEntries = if (!rawTranslation.isNullOrBlank()) {
            parseEntries(rawTranslation)
        } else {
            emptyList()
        }

        // Group consecutive/same-timestamp entries in file order so inline bilingual LRC lines
        // (e.g. "[00:18.19]Original" followed by "[00:18.19]译文") merge into one LyricLine.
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

        val merged = if (transEntries.isEmpty()) {
            groupedMain.map { (time, texts) ->
                val primary = texts.first()
                val inlineTrans = if (texts.size > 1) texts.drop(1).joinToString("\n") else null
                LyricLine(time, primary, inlineTrans)
            }
        } else {
            groupedMain.map { (time, texts) ->
                val primary = texts.first()
                val matchedTrans = transEntries.minByOrNull { kotlin.math.abs(it.first - time) }
                    ?.takeIf { kotlin.math.abs(it.first - time) <= 500L }
                    ?.second
                    ?: if (texts.size > 1) texts.drop(1).joinToString("\n") else null
                LyricLine(time, primary, matchedTrans)
            }
        }

        return ParsedLyrics(lines = merged, isSynced = true)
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
                val minutes = match.groupValues[1].toLongOrNull() ?: 0L
                val seconds = match.groupValues[2].toLongOrNull() ?: 0L
                val fracRaw = match.groupValues.getOrNull(3).orEmpty()
                val millis = when (fracRaw.length) {
                    0 -> 0L
                    1 -> (fracRaw.toLongOrNull() ?: 0L) * 100L
                    2 -> (fracRaw.toLongOrNull() ?: 0L) * 10L
                    else -> fracRaw.take(3).toLongOrNull() ?: 0L
                }
                val timestamp = (minutes * 60_000L + seconds * 1_000L + millis - offsetMs).coerceAtLeast(0L)
                entries.add(timestamp to text)
            }
        }

        entries.sortBy { it.first }
        return entries
    }
}
