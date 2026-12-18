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
    val endTimestampMs: Long = 0L,
    val speaker: String? = null,
    val isInterlude: Boolean = false
) {
    val hasWords: Boolean get() = words.isNotEmpty()
}

data class ParsedLyrics(
    val lines: List<LyricLine> = emptyList(),
    val isSynced: Boolean = true
) {
    val isEmpty: Boolean get() = lines.isEmpty()
    val isVerbatim: Boolean = lines.any { it.hasWords }
    val hasInterludes: Boolean = lines.any { it.isInterlude }
    val hasAnimatedContent: Boolean = isVerbatim || hasInterludes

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
                var targetIdx = nextIdx
                while (targetIdx + 1 < lines.size && lines[targetIdx + 1].timestampMs == nextTs) {
                    targetIdx++
                }
                return targetIdx
            }
        }
        return baseIndex
    }

    fun getActiveLine(positionMs: Long): LyricLine? {
        val index = findActiveIndex(positionMs)
        return lines.getOrNull(index)
    }

    /**
     * Inserts instrumental interlude placeholders (`•••`) into long silent gaps between lyric
     * sections so the previous lyric un-highlights during interludes and three karaoke countdown
     * dots sweep across before the next section begins.
     */
    fun withInterludes(
        minSilenceMs: Long = DEFAULT_INTERLUDE_MIN_SILENCE_MS,
        countdownMs: Long = DEFAULT_INTERLUDE_COUNTDOWN_MS
    ): ParsedLyrics {
        if (!isSynced || lines.isEmpty() || hasInterludes) return this
        val out = ArrayList<LyricLine>(lines.size + 4)

        val firstLine = lines.first()
        if (firstLine.timestampMs >= minSilenceMs && !LrcParser.isCreditLineText(firstLine.text)) {
            out.add(createInterludeLine(0L, firstLine.timestampMs, countdownMs))
        }

        for (i in lines.indices) {
            val current = lines[i]
            out.add(current)
            val next = lines.getOrNull(i + 1) ?: continue
            val nextStart = next.timestampMs
            if (nextStart <= current.timestampMs) continue

            val explicitEnd = when {
                current.hasWords -> maxOf(current.endTimestampMs, current.words.last().endMs)
                current.endTimestampMs > current.timestampMs && current.endTimestampMs < nextStart -> current.endTimestampMs
                else -> 0L
            }
            val hasExplicitEnd = explicitEnd > current.timestampMs
            val isCredit = LrcParser.isCreditLineText(current.text)
            val gapStart = if (hasExplicitEnd) {
                explicitEnd.coerceAtMost(nextStart)
            } else {
                val holdMs = if (isCredit) {
                    CREDIT_LINE_HOLD_MS
                } else {
                    estimateStandardLrcLineHoldMs(current.text)
                }
                (current.timestampMs + holdMs).coerceAtMost(nextStart)
            }

            val requiredSilenceMs = if (hasExplicitEnd || isCredit) {
                minSilenceMs
            } else {
                maxOf(minSilenceMs, STANDARD_LRC_MIN_SILENCE_MS)
            }
            if (nextStart - gapStart >= requiredSilenceMs) {
                out.add(createInterludeLine(gapStart, nextStart, countdownMs))
            }
        }

        return if (out.size == lines.size) this else copy(lines = out)
    }

    companion object {
        const val DEFAULT_INTERLUDE_MIN_SILENCE_MS = 5_000L
        const val DEFAULT_INTERLUDE_COUNTDOWN_MS = 4_200L
        private const val STANDARD_LRC_MIN_SILENCE_MS = 6_500L
        private const val CREDIT_LINE_HOLD_MS = 2_500L
        private const val EST_CJK_CHAR_DURATION_MS = 480L
        private const val EST_LATIN_CHAR_DURATION_MS = 140L
        private const val MIN_LINE_HOLD_MS = 5_500L
        private const val MAX_LINE_HOLD_MS = 8_500L
        private const val INTERLUDE_PLACEHOLDER_TEXT = "•••"

        private fun estimateStandardLrcLineHoldMs(text: String): Long {
            var estMs = 0L
            for (ch in text) {
                estMs += when {
                    ch.isWhitespace() -> 80L
                    ch.code >= 0x2E80 -> EST_CJK_CHAR_DURATION_MS
                    else -> EST_LATIN_CHAR_DURATION_MS
                }
            }
            return estMs.coerceIn(MIN_LINE_HOLD_MS, MAX_LINE_HOLD_MS)
        }

        private fun createInterludeLine(
            startMs: Long,
            nextLineStartMs: Long,
            countdownMs: Long
        ): LyricLine {
            val duration = (nextLineStartMs - startMs).coerceAtLeast(1L)
            val effectiveCountdown = minOf(countdownMs, duration).coerceAtLeast(1L)
            val countdownStart = nextLineStartMs - effectiveCountdown
            val dotDur = (effectiveCountdown / 3L).coerceAtLeast(1L)
            val dot3Start = countdownStart + dotDur * 2L
            val dot3Dur = (nextLineStartMs - dot3Start).coerceAtLeast(1L)
            val words = listOf(
                LyricWord(startMs = countdownStart, durationMs = dotDur, text = "•"),
                LyricWord(startMs = countdownStart + dotDur, durationMs = dotDur, text = "•"),
                LyricWord(startMs = dot3Start, durationMs = dot3Dur, text = "•")
            )
            return LyricLine(
                timestampMs = startMs,
                text = INTERLUDE_PLACEHOLDER_TEXT,
                words = words,
                endTimestampMs = nextLineStartMs,
                isInterlude = true
            )
        }
    }
}

object LrcParser {

    private const val TRANSLATION_MATCH_TOLERANCE_MS = 600L
    private const val SPEAKER_FOLD_WINDOW_MS = 1200L

    private val TIME_TAG_REGEX = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")
    private val ENHANCED_WORD_TAG_REGEX = Regex("""<(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?>""")
    private val OFFSET_TAG_REGEX = Regex("""\[offset:([+-]?\d+)]""", RegexOption.IGNORE_CASE)
    private val WHITESPACE_REGEX = Regex("""\s+""")

    private const val CREDIT_ROLE_TOKEN =
        """作词|作曲|编曲|制作人?|配唱制作人?|联合制作|词曲编|词曲|词|曲|演唱|歌手|混音师?|混音室|混音|缩混|母带师?|母带室|母带|录音师?|录音室|录音|和声编写|和声|和音|弦乐编写|弦乐|吉他|贝斯|贝司|鼓|打击乐|键盘|钢琴|提琴|小提琴|大提琴|萨克斯|小号|长笛|唢呐|古筝|二胡|琵琶|合成器|采样|编程|声乐指导|人声编辑|音频编辑|后期|监制|出品人?|出品方|联合出品|统筹|发行方?|版权|企划|策划|文案|封面|海报|视觉|特别鸣谢|鸣谢|原唱|翻唱|翻译|校对|时间轴|OP|SP|Lyricist|Composer|Arranger|Executive\s+Producer|Producer|Vocals?|Backing\s+Vocals?|Background\s+Vocals?|Artist|Singer|Lyrics?|Music|Guitar|Bass|Drums|Keyboards?|Piano|Strings?|Programming|Mix(?:ing)?|Master(?:ing)?|Publisher|Copyright"""
    private val CREDIT_LINE_REGEX = Regex(
        """^(?:(?:$CREDIT_ROLE_TOKEN)(?:\s*[/&、,，]\s*(?:$CREDIT_ROLE_TOKEN))*\s*[:：]\s*.+|(?:Written|Composed|Arranged|Lyrics|Music|Produced|Co-?produced|Recorded|Mixed|Mastered|Engineered)\s+by(?:\s*[:：])?\s+.+)$""",
        RegexOption.IGNORE_CASE
    )
    private val NETEASE_JSON_T_REGEX = Regex(""""t"\s*:\s*(-?\d+)""")
    private val NETEASE_JSON_C_REGEX = Regex(""""c"\s*:\s*\[""")
    private val NETEASE_JSON_TX_KEY_REGEX = Regex(""""tx"\s*:\s*"""")
    private val STRICT_ROLE_OR_SECTION_REGEX = Regex(
        """^(?:男|女|合|合唱|齐唱|众|独唱|领唱|伴唱|和声|男声|女声|男合|女合|男女|男女合|男[/&+、]女|女[/&+、]男|前奏|间奏|尾奏|主歌\s*\d*|副歌\s*\d*|桥段|独白|纯音乐|Intro|Outro|Verse(?:\s*\d+)?|Pre-?Chorus(?:\s*\d+)?|Post-?Chorus(?:\s*\d+)?|Chorus(?:\s*\d+)?|Bridge(?:\s*\d+)?|Hook(?:\s*\d+)?|Interlude|Instrumental|Solo|Refrain|Breakdown|All|Both|Duet|Male|Female|Choir)$""",
        RegexOption.IGNORE_CASE
    )

    // NetEase YRC: [lineStart,lineDuration](wordStart,wordDuration,0)word
    private val YRC_LINE_REGEX = Regex("""^\[\s*(-?\d+)\s*,\s*(-?\d+)\s*](.+)$""")
    private val YRC_LRC_TIME_LINE_REGEX = Regex("""^\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?](.+)$""")
    private val YRC_WORD_TAG_REGEX = Regex("""\(\s*(-?\d+)\s*,\s*(-?\d+)\s*,\s*-?\d+\s*\)""")
    private val YRC_WORD_2ARG_TAG_REGEX = Regex("""\(\s*(-?\d+)\s*,\s*(-?\d+)\s*\)""")
    private val YRC_WORD_2ARG_BODY_PREFIX_REGEX = Regex("""^\(\s*-?\d+\s*,\s*-?\d+\s*\)""")
    private val LRC_METADATA_TAG_REGEX = Regex("""^\[(?:ti|ar|al|au|by|offset|re|ve|kana|length|total)\s*:.*]$""", RegexOption.IGNORE_CASE)

    // Kugou KRC: [lineStart,lineDuration]<wordOffset,wordDuration,0>word
    private val KRC_WORD_TAG_REGEX = Regex("""<\s*(-?\d+)\s*,\s*(-?\d+)\s*,\s*-?\d+\s*>""")

    // QQ QRC: [lineStart,lineDuration]word(wordStart,wordDuration)...
    private val QRC_WORD_TAG_REGEX = Regex("""\(\s*(-?\d+)\s*,\s*(-?\d+)\s*\)""")
    private val QRC_XML_CONTENT_REGEX = Regex("""LyricContent="([^"]*)"""")

    private val BASE64_DECODE_TABLE = IntArray(128) { -1 }.apply {
        for (c in 'A'..'Z') this[c.code] = c.code - 'A'.code
        for (c in 'a'..'z') this[c.code] = c.code - 'a'.code + 26
        for (c in '0'..'9') this[c.code] = c.code - '0'.code + 52
        this['+'.code] = 62
        this['-'.code] = 62
        this['/'.code] = 63
        this['_'.code] = 63
    }

    // TTML / AMLL verbatim: <p begin="..." end="...">...<span begin="..." end="...">word</span>...</p>
    private val TTML_P_REGEX = Regex("""<p\b([^>]*)>(.*?)</p>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val TTML_SPAN_REGEX = Regex("""<span\b([^>]*)>(.*?)</span>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val TTML_ATTR_BEGIN_REGEX = Regex("""\bbegin\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val TTML_ATTR_END_REGEX = Regex("""\bend\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val TTML_ATTR_DUR_REGEX = Regex("""\bdur\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val XML_TAG_REGEX = Regex("""<[^>]+>""")

    private val KRC_XOR_KEY = byteArrayOf(
        0x40, 0x47, 0x61, 0x77, 0x5E, 0x32, 0x74, 0x47,
        0x51, 0x36, 0x31, 0x2D, 0xCE.toByte(), 0xD2.toByte(), 0x6E, 0x69
    )

    fun parse(
        rawLrc: String?,
        rawTranslation: String? = null,
        rawVerbatim: String? = null
    ): ParsedLyrics {
        val cleanLrcInput = rawLrc?.let(::stripBom)
        val cleanTransInput = rawTranslation?.let(::stripBom)
        val cleanVerbatimInput = rawVerbatim?.let(::stripBom)

        val unwrappedVerbatim = cleanVerbatimInput?.let(::tryUnwrapJsonLyricBundle)
        val unwrappedLrc = if (unwrappedVerbatim == null) cleanLrcInput?.let(::tryUnwrapJsonLyricBundle) else null

        val effectiveVerbatim = unwrappedVerbatim?.verbatim ?: unwrappedLrc?.verbatim ?: cleanVerbatimInput
        val effectiveLrc = unwrappedLrc?.lrc ?: unwrappedVerbatim?.lrc ?: cleanLrcInput
        val effectiveTrans = cleanTransInput
            ?.takeIf { it.isNotBlank() }
            ?: unwrappedVerbatim?.tlyric
            ?: unwrappedLrc?.tlyric

        val transEntries = if (!effectiveTrans.isNullOrBlank()) {
            parseEntries(effectiveTrans)
        } else {
            emptyList()
        }

        // 1. Try explicit verbatim payload first (yrc / qrc / krc / ttml / enhanced lrc)
        if (!effectiveVerbatim.isNullOrBlank()) {
            val verbatimLines = parseVerbatimLines(effectiveVerbatim)
            if (verbatimLines.isNotEmpty()) {
                val withCredits = mergeLeadingCreditsFromLrc(verbatimLines, effectiveLrc)
                return ParsedLyrics(
                    lines = foldSpeakerLabels(mergeTranslations(withCredits, transEntries)),
                    isSynced = true
                )
            }
        }

        if (effectiveLrc.isNullOrBlank()) return ParsedLyrics()

        // 2. Auto-detect verbatim formats embedded directly in effectiveLrc
        val embeddedVerbatim = parseVerbatimLines(effectiveLrc)
        if (embeddedVerbatim.isNotEmpty()) {
            return ParsedLyrics(
                lines = foldSpeakerLabels(mergeTranslations(embeddedVerbatim, transEntries)),
                isSynced = true
            )
        }

        // 3. Standard LRC (with optional enhanced <mm:ss.xx> tags inside lines)
        val mainEntries = parseEntries(effectiveLrc)
        if (mainEntries.isEmpty()) {
            val plainLines = effectiveLrc.lines()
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

        val merged = if (transEntries.isNotEmpty()) {
            val baseLines = ArrayList<LyricLine>(mainEntries.size)
            for (idx in groupedMain.indices) {
                val (time, texts) = groupedMain[idx]
                val nextStart = groupedMain.getOrNull(idx + 1)?.first ?: 0L
                for (rawText in texts) {
                    baseLines.add(buildLrcLine(time, rawText, nextStart))
                }
            }
            foldSpeakerLabels(mergeTranslations(baseLines, transEntries))
        } else {
            val inlineLines = ArrayList<LyricLine>(mainEntries.size)
            for (idx in groupedMain.indices) {
                val (time, texts) = groupedMain[idx]
                val nextStart = groupedMain.getOrNull(idx + 1)?.first ?: 0L
                if (texts.size == 1) {
                    inlineLines.add(buildLrcLine(time, texts[0], nextStart))
                    continue
                }

                var cursor = 0
                while (texts.size - cursor > 1) {
                    val cleanHead = stripEnhancedTags(texts[cursor])
                    if (isStrictNonLyricLabel(cleanHead)) {
                        inlineLines.add(buildLrcLine(time, texts[cursor], nextStart))
                        cursor++
                    } else if (isBracketedSpeakerCandidate(cleanHead)) {
                        val remainingCount = texts.size - cursor
                        if (remainingCount == 2 &&
                            isLikelyInlineTranslationPair(cleanHead, stripEnhancedTags(texts[cursor + 1]))
                        ) {
                            break
                        }
                        inlineLines.add(buildLrcLine(time, texts[cursor], nextStart))
                        cursor++
                    } else {
                        break
                    }
                }

                val bodyTexts = texts.subList(cursor, texts.size)
                if (bodyTexts.size == 1) {
                    inlineLines.add(buildLrcLine(time, bodyTexts[0], nextStart))
                } else {
                    val inlineTrans = bodyTexts.drop(1)
                        .map { it.trim() }
                        .filter { it.isNotEmpty() && it != "//" }
                        .joinToString("\n")
                        .takeIf { it.isNotBlank() }
                    inlineLines.add(buildLrcLine(time, bodyTexts[0], nextStart, translation = inlineTrans))
                }
            }
            foldSpeakerLabels(inlineLines)
        }

        return ParsedLyrics(lines = merged, isSynced = true)
    }

    private fun buildLrcLine(
        time: Long,
        rawText: String,
        nextStart: Long,
        translation: String? = null
    ): LyricLine {
        val enhanced = parseEnhancedLrcWords(time, rawText, nextStart)
        val cleanText = if (enhanced.isNotEmpty()) {
            enhanced.joinToString("") { it.text }.trim()
        } else {
            rawText
        }
        val endTs = when {
            enhanced.isNotEmpty() -> enhanced.last().endMs
            nextStart > time -> nextStart
            else -> 0L
        }
        return LyricLine(
            timestampMs = time,
            text = cleanText,
            translation = translation,
            words = enhanced,
            endTimestampMs = endTs
        )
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

    fun looksLikeVerbatim(raw: String?): Boolean {
        if (raw.isNullOrBlank()) return false
        val clean = stripBom(raw)
        val unwrapped = tryUnwrapJsonLyricBundle(clean)
        if (unwrapped?.verbatim != null) return true
        val target = unwrapped?.lrc ?: clean
        if (parseVerbatimLines(target).isNotEmpty()) return true
        return ENHANCED_WORD_TAG_REGEX.containsMatchIn(target)
    }

    /**
     * Extracts bilingual translation lines (e.g. `[00:10.00]Original` + `[00:10.00]Translation`)
     * from a standard LRC file so a paired `.yrc` file can inherit translations.
     */
    fun extractBilingualTranslations(rawLrc: String?): String? {
        if (rawLrc.isNullOrBlank()) return null
        val entries = parseEntries(stripBom(rawLrc))
        if (entries.size < 2) return null

        val grouped = LinkedHashMap<Long, MutableList<String>>()
        for ((ts, text) in entries) {
            grouped.getOrPut(ts) { ArrayList(2) }.add(text)
        }
        val out = StringBuilder()
        for ((ts, rawTexts) in grouped) {
            val texts = rawTexts.distinct()
            if (texts.size < 2) continue
            var cursor = 0
            while (texts.size - cursor > 1) {
                val head = stripEnhancedTags(texts[cursor])
                if (isStrictNonLyricLabel(head)) {
                    cursor++
                } else if (isBracketedSpeakerCandidate(head) &&
                    !(texts.size - cursor == 2 && isLikelyInlineTranslationPair(head, stripEnhancedTags(texts[cursor + 1])))
                ) {
                    cursor++
                } else {
                    break
                }
            }
            val body = texts.subList(cursor, texts.size)
            if (body.size < 2) continue
            for (k in 1 until body.size) {
                val trans = stripEnhancedTags(body[k]).trim()
                if (trans.isNotEmpty() && trans != "//" && !isStrictNonLyricLabel(trans)) {
                    out.append(formatLrcTimestamp(ts)).append(trans).append('\n')
                }
            }
        }
        return out.toString().takeIf { it.isNotBlank() }
    }

    private fun parseVerbatimLines(rawInput: String): List<LyricLine> {
        val normalized = normalizeVerbatimPayload(rawInput) ?: return emptyList()

        // Try YRC: [start,dur](wStart,wDur,0)text
        val yrcLines = parseYrc(normalized)
        if (yrcLines.isNotEmpty()) return yrcLines

        // Try KRC: [start,dur]<offset,dur,0>text
        val krcLines = parseKrc(normalized)
        if (krcLines.isNotEmpty()) return krcLines

        // Try 2-arg prefix YRC: [start,dur](wStart,wDur)text (must precede QRC since body starts with '(digits,digits)')
        val prefix2ArgLines = parseYrcPrefix2Arg(normalized)
        if (prefix2ArgLines.isNotEmpty()) return prefix2ArgLines

        // Try QRC: [start,dur]text(wStart,wDur)
        val qrcLines = parseQrc(normalized)
        if (qrcLines.isNotEmpty()) return qrcLines

        // Try TTML: <p begin="..."><span begin="..." end="...">word</span></p>
        val ttmlLines = parseTtml(normalized)
        if (ttmlLines.isNotEmpty()) return ttmlLines

        // Try Enhanced LRC: [mm:ss.xx]<mm:ss.xx>word
        val enhancedLines = parseEnhancedLrcDocument(normalized)
        if (enhancedLines.isNotEmpty()) return enhancedLines

        return emptyList()
    }

    private fun normalizeVerbatimPayload(rawInput: String): String? {
        val trimmed = stripBom(rawInput).trim()
        if (trimmed.isEmpty()) return null

        // Base64-wrapped KRC (common in Kugou lyric responses)
        if (!trimmed.contains('\n') && !trimmed.startsWith("[") && !trimmed.startsWith("<") && !trimmed.startsWith("{")) {
            val decoded = decodeBase64Flexible(trimmed)
            if (decoded != null) {
                decodeKrcBytes(decoded)?.let { return stripBom(it) }
                val utf8 = stripBom(String(decoded, StandardCharsets.UTF_8))
                if (utf8.contains("[") || utf8.contains("<")) return utf8
            }
        }

        // QRC XML wrapper
        if (trimmed.contains("LyricContent=\"")) {
            val match = QRC_XML_CONTENT_REGEX.find(trimmed)
            if (match != null) {
                return stripBom(unescapeXml(match.groupValues[1]))
            }
        }
        return trimmed
    }

    private data class RawYrcParsedLine(
        val rawLineStart: Long,
        val rawLineDur: Long,
        val rawWords: List<Triple<Long, Long, String>>
    )

    private fun parseYrc(raw: String): List<LyricLine> {
        if (raw.indexOf('[') < 0 || raw.indexOf('(') < 0 || raw.indexOf(',') < 0) return emptyList()
        var offsetMs = 0L
        if (raw.contains("offset", ignoreCase = true)) {
            OFFSET_TAG_REGEX.find(raw)?.let { offsetMs = it.groupValues[1].toLongOrNull() ?: 0L }
        }

        val parsedWordLines = ArrayList<RawYrcParsedLine>()
        val fallbackPlainLines = ArrayList<Pair<Long, Pair<Long, String>>>()

        for (line in raw.lineSequence()) {
            val trimmed = stripBom(line).trim()
            if (trimmed.isEmpty()) continue
            if (trimmed.startsWith("{")) {
                parseNetEaseJsonCreditLine(trimmed, 0L)?.let { (creditTs, creditText) ->
                    fallbackPlainLines.add(creditTs to (0L to creditText))
                }
                continue
            }
            if (LRC_METADATA_TAG_REGEX.matches(trimmed)) continue

            val headerMatch = YRC_LINE_REGEX.matchEntire(trimmed)
            val lrcHeaderMatch = if (headerMatch == null) YRC_LRC_TIME_LINE_REGEX.matchEntire(trimmed) else null

            val rawLineStart: Long
            val rawLineDur: Long
            val body: String
            when {
                headerMatch != null -> {
                    rawLineStart = headerMatch.groupValues[1].toLongOrNull() ?: continue
                    rawLineDur = (headerMatch.groupValues[2].toLongOrNull() ?: 0L).coerceAtLeast(0L)
                    body = headerMatch.groupValues[3]
                }
                lrcHeaderMatch != null -> {
                    rawLineStart = parseTimeTagMillis(
                        lrcHeaderMatch.groupValues[1],
                        lrcHeaderMatch.groupValues[2],
                        lrcHeaderMatch.groupValues.getOrNull(3).orEmpty()
                    )
                    rawLineDur = 0L
                    body = lrcHeaderMatch.groupValues[4]
                }
                else -> continue
            }

            var match = YRC_WORD_TAG_REGEX.find(body)
            if (match == null) {
                val cleanPlain = body.trim()
                if (cleanPlain.isNotEmpty() && !cleanPlain.startsWith("<")) {
                    fallbackPlainLines.add(rawLineStart to (rawLineDur to cleanPlain))
                }
                continue
            }

            val rawWords = ArrayList<Triple<Long, Long, String>>(16)
            while (match != null) {
                val nextMatch = match.next()
                val textStart = match.range.last + 1
                val textEnd = nextMatch?.range?.first ?: body.length
                val wText = if (textEnd > textStart) body.substring(textStart, textEnd) else ""
                if (wText.isNotEmpty()) {
                    val wStart = match.groupValues[1].toLongOrNull()
                    if (wStart != null) {
                        val wDur = (match.groupValues[2].toLongOrNull() ?: 0L).coerceAtLeast(1L)
                        rawWords.add(Triple(wStart, wDur, wText))
                    }
                }
                match = nextMatch
            }
            if (rawWords.isNotEmpty()) {
                parsedWordLines.add(RawYrcParsedLine(rawLineStart, rawLineDur, rawWords))
            }
        }

        if (parsedWordLines.isEmpty()) return emptyList()

        // Detect whether word timestamps are relative offsets to lineStart (some converters write [lineStart,dur](0,dur,0)...)
        val nonZeroLines = parsedWordLines.filter { it.rawLineStart >= 1000L }
        val usesRelativeWordOffsets = nonZeroLines.isNotEmpty() && nonZeroLines.all { line ->
            val maxRelLimit = if (line.rawLineDur > 0L) line.rawLineDur + 2_000L else Long.MAX_VALUE
            line.rawWords.all { (wStart, _, _) ->
                wStart in 0L until line.rawLineStart && wStart <= maxRelLimit
            }
        }

        val out = ArrayList<LyricLine>(parsedWordLines.size + fallbackPlainLines.size)
        for (item in parsedWordLines) {
            val lineStart = (item.rawLineStart.coerceAtLeast(0L) - offsetMs).coerceAtLeast(0L)
            val words = ArrayList<LyricWord>(item.rawWords.size)
            val textSb = StringBuilder()
            for ((rawWStart, wDur, wText) in item.rawWords) {
                val absRawStart = if (usesRelativeWordOffsets) {
                    item.rawLineStart.coerceAtLeast(0L) + rawWStart
                } else {
                    rawWStart.coerceAtLeast(0L)
                }
                val wordStart = (absRawStart - offsetMs).coerceAtLeast(0L)
                words.add(LyricWord(startMs = wordStart, durationMs = wDur, text = wText))
                textSb.append(wText)
            }
            val cleanText = textSb.toString().trim()
            if (cleanText.isEmpty() || words.isEmpty()) continue
            out.add(
                LyricLine(
                    timestampMs = lineStart,
                    text = cleanText,
                    words = words,
                    endTimestampMs = (lineStart + item.rawLineDur).coerceAtLeast(words.last().endMs)
                )
            )
        }

        if (out.isNotEmpty() && fallbackPlainLines.isNotEmpty()) {
            for ((rawStart, durAndText) in fallbackPlainLines) {
                val lineStart = (rawStart.coerceAtLeast(0L) - offsetMs).coerceAtLeast(0L)
                val lineDur = durAndText.first
                out.add(
                    LyricLine(
                        timestampMs = lineStart,
                        text = durAndText.second,
                        endTimestampMs = if (lineDur > 0L) lineStart + lineDur else 0L
                    )
                )
            }
        }

        out.sortBy { it.timestampMs }
        return out
    }

    private fun parseYrcPrefix2Arg(raw: String): List<LyricLine> {
        if (raw.indexOf('[') < 0 || raw.indexOf('(') < 0 || raw.indexOf(',') < 0) return emptyList()
        var offsetMs = 0L
        if (raw.contains("offset", ignoreCase = true)) {
            OFFSET_TAG_REGEX.find(raw)?.let { offsetMs = it.groupValues[1].toLongOrNull() ?: 0L }
        }

        val out = ArrayList<LyricLine>()
        val creditLines = ArrayList<LyricLine>()
        for (line in raw.lineSequence()) {
            val trimmed = stripBom(line).trim()
            if (trimmed.isEmpty()) continue
            if (trimmed.startsWith("{")) {
                parseNetEaseJsonCreditLine(trimmed, offsetMs)?.let { (creditTs, creditText) ->
                    creditLines.add(LyricLine(timestampMs = creditTs, text = creditText))
                }
                continue
            }
            val m = YRC_LINE_REGEX.matchEntire(trimmed) ?: continue
            val body = m.groupValues[3]
            val bodyTrimmed = body.trimStart()
            if (!bodyTrimmed.startsWith("(")) continue
            if (!YRC_WORD_2ARG_BODY_PREFIX_REGEX.containsMatchIn(bodyTrimmed)) continue

            val rawLineStart = m.groupValues[1].toLongOrNull()?.coerceAtLeast(0L) ?: continue
            val lineStart = (rawLineStart - offsetMs).coerceAtLeast(0L)
            val lineDur = (m.groupValues[2].toLongOrNull() ?: 0L).coerceAtLeast(0L)
            var wm: MatchResult? = YRC_WORD_2ARG_TAG_REGEX.find(body) ?: continue

            val words = ArrayList<LyricWord>(16)
            val textSb = StringBuilder()
            while (wm != null) {
                val cur = wm
                val nextWm = cur.next()
                val textStart = cur.range.last + 1
                val textEnd = nextWm?.range?.first ?: body.length
                val wText = if (textEnd > textStart) body.substring(textStart, textEnd) else ""
                if (wText.isNotEmpty()) {
                    val rawWordStart = cur.groupValues[1].toLongOrNull()
                    if (rawWordStart != null) {
                        val wStart = (rawWordStart.coerceAtLeast(0L) - offsetMs).coerceAtLeast(0L)
                        val wDur = (cur.groupValues[2].toLongOrNull() ?: 0L).coerceAtLeast(1L)
                        words.add(LyricWord(startMs = wStart, durationMs = wDur, text = wText))
                        textSb.append(wText)
                    }
                }
                wm = nextWm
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
        if (out.isEmpty()) return emptyList()
        if (creditLines.isNotEmpty()) {
            out.addAll(creditLines)
        }
        out.sortBy { it.timestampMs }
        return out
    }

    private fun parseEnhancedLrcDocument(raw: String): List<LyricLine> {
        if (!ENHANCED_WORD_TAG_REGEX.containsMatchIn(raw)) return emptyList()
        val entries = parseEntries(raw)
        if (entries.isEmpty()) return emptyList()
        val lines = ArrayList<LyricLine>(entries.size)
        var hasAnyWords = false
        for (idx in entries.indices) {
            val (time, text) = entries[idx]
            val nextStart = entries.getOrNull(idx + 1)?.first ?: 0L
            val built = buildLrcLine(time, text, nextStart)
            if (built.hasWords) hasAnyWords = true
            lines.add(built)
        }
        return if (hasAnyWords) lines else emptyList()
    }

    private fun parseTtml(raw: String): List<LyricLine> {
        if (!raw.contains("<p", ignoreCase = true) || !raw.contains("<span", ignoreCase = true)) {
            return emptyList()
        }
        val out = ArrayList<LyricLine>()
        for (pMatch in TTML_P_REGEX.findAll(raw)) {
            val pAttrs = pMatch.groupValues[1]
            val pBody = pMatch.groupValues[2]
            val pBegin = TTML_ATTR_BEGIN_REGEX.find(pAttrs)?.groupValues?.getOrNull(1)?.let(::parseTtmlTimestampMs)
            val pEnd = TTML_ATTR_END_REGEX.find(pAttrs)?.groupValues?.getOrNull(1)?.let(::parseTtmlTimestampMs)

            val words = ArrayList<LyricWord>()
            val textSb = StringBuilder()
            for (sMatch in TTML_SPAN_REGEX.findAll(pBody)) {
                val sAttrs = sMatch.groupValues[1]
                val sBegin = TTML_ATTR_BEGIN_REGEX.find(sAttrs)?.groupValues?.getOrNull(1)?.let(::parseTtmlTimestampMs)
                    ?: continue
                val sEnd = TTML_ATTR_END_REGEX.find(sAttrs)?.groupValues?.getOrNull(1)?.let(::parseTtmlTimestampMs)
                val sDur = TTML_ATTR_DUR_REGEX.find(sAttrs)?.groupValues?.getOrNull(1)?.let(::parseTtmlTimestampMs)
                val rawWord = unescapeXml(XML_TAG_REGEX.replace(sMatch.groupValues[2], ""))
                if (rawWord.isEmpty()) continue
                val wordDur = when {
                    sEnd != null && sEnd > sBegin -> sEnd - sBegin
                    sDur != null && sDur > 0L -> sDur
                    else -> 200L
                }.coerceAtLeast(1L)
                words.add(LyricWord(startMs = sBegin, durationMs = wordDur, text = rawWord))
                textSb.append(rawWord)
            }
            val cleanText = textSb.toString().trim()
            if (cleanText.isEmpty() || words.isEmpty()) continue
            val lineStart = pBegin ?: words.first().startMs
            val lineEnd = (pEnd ?: words.last().endMs).coerceAtLeast(words.last().endMs)
            out.add(
                LyricLine(
                    timestampMs = lineStart,
                    text = cleanText,
                    words = words,
                    endTimestampMs = lineEnd
                )
            )
        }
        out.sortBy { it.timestampMs }
        return out
    }

    private fun parseTtmlTimestampMs(raw: String): Long? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.endsWith("ms", ignoreCase = true)) {
            return trimmed.dropLast(2).toDoubleOrNull()?.toLong()?.coerceAtLeast(0L)
        }
        if (trimmed.endsWith("s", ignoreCase = true)) {
            return (trimmed.dropLast(1).toDoubleOrNull()?.times(1000.0))?.toLong()?.coerceAtLeast(0L)
        }
        val parts = trimmed.split(':')
        return when (parts.size) {
            1 -> (parts[0].toDoubleOrNull()?.times(1000.0))?.toLong()?.coerceAtLeast(0L)
            2 -> {
                val m = parts[0].toLongOrNull() ?: return null
                val s = parts[1].toDoubleOrNull() ?: return null
                (m * 60_000L + (s * 1000.0).toLong()).coerceAtLeast(0L)
            }
            3 -> {
                val h = parts[0].toLongOrNull() ?: return null
                val m = parts[1].toLongOrNull() ?: return null
                val s = parts[2].toDoubleOrNull() ?: return null
                (h * 3_600_000L + m * 60_000L + (s * 1000.0).toLong()).coerceAtLeast(0L)
            }
            else -> null
        }
    }

    private fun stripBom(value: String): String {
        return if (value.startsWith('\uFEFF')) value.substring(1) else value
    }

    private fun formatLrcTimestamp(ms: Long): String {
        val clamped = ms.coerceAtLeast(0L)
        val minutes = clamped / 60_000L
        val seconds = (clamped % 60_000L) / 1_000L
        val millis = clamped % 1_000L
        return buildString(11) {
            append('[')
            if (minutes < 10L) append('0')
            append(minutes)
            append(':')
            if (seconds < 10L) append('0')
            append(seconds)
            append('.')
            if (millis < 100L) append('0')
            if (millis < 10L) append('0')
            append(millis)
            append(']')
        }
    }

    private data class JsonLyricBundle(
        val lrc: String? = null,
        val tlyric: String? = null,
        val verbatim: String? = null
    )

    private fun tryUnwrapJsonLyricBundle(raw: String): JsonLyricBundle? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
        // Skip single-line NetEase YRC credit objects like {"t":0,"c":[{"tx":"..."}]}
        if (!trimmed.contains("\"yrc\"") &&
            !trimmed.contains("\"qrc\"") &&
            !trimmed.contains("\"krc\"") &&
            !trimmed.contains("\"lrc\"") &&
            !trimmed.contains("\"lyric\"") &&
            !trimmed.contains("\"verbatim\"")
        ) {
            return null
        }

        val yrc = extractNestedJsonLyric(trimmed, "yrc")
            ?: extractNestedJsonLyric(trimmed, "qrc")
            ?: extractNestedJsonLyric(trimmed, "krc")
            ?: extractNestedJsonLyric(trimmed, "verbatim")
        val lrc = extractNestedJsonLyric(trimmed, "lrc")
            ?: extractJsonStringField(trimmed, "lyric")
        val tlyric = extractNestedJsonLyric(trimmed, "tlyric")
            ?: extractNestedJsonLyric(trimmed, "translation")
            ?: extractNestedJsonLyric(trimmed, "trans")
        if (yrc == null && lrc == null && tlyric == null) return null
        return JsonLyricBundle(lrc = lrc, tlyric = tlyric, verbatim = yrc)
    }

    private fun extractNestedJsonLyric(json: String, key: String): String? {
        val direct = extractJsonStringField(json, key)
        if (!direct.isNullOrBlank()) return direct
        val objStart = findJsonFieldValueStart(json, key, '{') ?: return null
        var depth = 0
        var inString = false
        var escaped = false
        var objEnd = -1
        for (i in objStart until json.length) {
            val ch = json[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            objEnd = i
                            break
                        }
                    }
                }
            }
        }
        if (objEnd <= objStart) return null
        val sub = json.substring(objStart, objEnd + 1)
        return extractJsonStringField(sub, "lyric")?.takeIf { it.isNotBlank() }
    }

    private fun extractJsonStringField(json: String, key: String): String? {
        val quoteStart = findJsonFieldValueStart(json, key, '"') ?: return null
        val parsed = readJsonStringValue(json, quoteStart + 1) ?: return null
        return parsed.first.takeIf { it.isNotBlank() }
    }

    private fun findJsonFieldValueStart(json: String, key: String, expectedOpenChar: Char): Int? {
        val quotedKey = "\"$key\""
        var fromIndex = 0
        while (fromIndex < json.length) {
            val idx = json.indexOf(quotedKey, fromIndex)
            if (idx < 0) return null
            var pos = idx + quotedKey.length
            while (pos < json.length && json[pos].isWhitespace()) pos++
            if (pos < json.length && json[pos] == ':') {
                pos++
                while (pos < json.length && json[pos].isWhitespace()) pos++
                if (pos < json.length && json[pos] == expectedOpenChar) {
                    return pos
                }
            }
            fromIndex = idx + quotedKey.length
        }
        return null
    }

    private fun readJsonStringValue(json: String, contentStart: Int): Pair<String, Int>? {
        var i = contentStart
        val sb = StringBuilder()
        var escaped = false
        while (i < json.length) {
            val ch = json[i]
            if (escaped) {
                when (ch) {
                    '\\' -> sb.append('\\')
                    '"' -> sb.append('"')
                    '/' -> sb.append('/')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    'u' -> {
                        if (i + 4 < json.length) {
                            val code = json.substring(i + 1, i + 5).toIntOrNull(16)
                            if (code != null) {
                                sb.append(code.toChar())
                                i += 4
                            }
                        }
                    }
                    else -> sb.append(ch)
                }
                escaped = false
            } else {
                when (ch) {
                    '\\' -> escaped = true
                    '"' -> return sb.toString() to i
                    else -> sb.append(ch)
                }
            }
            i++
        }
        return null
    }

    private fun parseNetEaseJsonCreditLine(trimmedLine: String, offsetMs: Long): Pair<Long, String>? {
        if (!trimmedLine.startsWith("{") || !trimmedLine.endsWith("}")) return null
        if (trimmedLine.contains("\"yrc\"") ||
            trimmedLine.contains("\"qrc\"") ||
            trimmedLine.contains("\"krc\"") ||
            trimmedLine.contains("\"lrc\"") ||
            trimmedLine.contains("\"lyric\"") ||
            trimmedLine.contains("\"verbatim\"")
        ) {
            return null
        }
        val tMatch = NETEASE_JSON_T_REGEX.find(trimmedLine) ?: return null
        val rawT = tMatch.groupValues[1].toLongOrNull() ?: return null
        val cMatch = NETEASE_JSON_C_REGEX.find(trimmedLine) ?: return null
        val arrStart = cMatch.range.last
        var depth = 0
        var inString = false
        var escaped = false
        var arrEnd = -1
        for (i in arrStart until trimmedLine.length) {
            val ch = trimmedLine[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) {
                            arrEnd = i
                            break
                        }
                    }
                }
            }
        }
        if (arrEnd <= arrStart) return null
        val arrContent = trimmedLine.substring(arrStart, arrEnd + 1)
        val sb = StringBuilder()
        var searchFrom = 0
        while (searchFrom < arrContent.length) {
            val txMatch = NETEASE_JSON_TX_KEY_REGEX.find(arrContent, searchFrom) ?: break
            val parsed = readJsonStringValue(arrContent, txMatch.range.last + 1) ?: break
            sb.append(parsed.first)
            searchFrom = parsed.second + 1
        }
        val text = sb.toString().trim()
        if (text.isEmpty()) return null
        val timestamp = (rawT.coerceAtLeast(0L) - offsetMs).coerceAtLeast(0L)
        return timestamp to text
    }

    private fun mergeLeadingCreditsFromLrc(
        verbatimLines: List<LyricLine>,
        rawLrc: String?
    ): List<LyricLine> {
        if (rawLrc.isNullOrBlank()) return verbatimLines
        if (verbatimLines.any { isCreditLine(it.text) }) return verbatimLines
        val lrcEntries = parseEntries(rawLrc)
        if (lrcEntries.isEmpty()) return verbatimLines
        val existingTexts = verbatimLines.mapTo(HashSet()) { normalizeLabelComparison(it.text) }
        val extraCredits = ArrayList<LyricLine>()
        for ((ts, text) in lrcEntries) {
            val clean = stripEnhancedTags(text).trim()
            if (clean.isNotEmpty() && isCreditLine(clean) && existingTexts.add(normalizeLabelComparison(clean))) {
                extraCredits.add(LyricLine(timestampMs = ts, text = clean))
            }
        }
        if (extraCredits.isEmpty()) return verbatimLines
        val merged = ArrayList<LyricLine>(extraCredits.size + verbatimLines.size)
        merged.addAll(extraCredits)
        merged.addAll(verbatimLines)
        merged.sortBy { it.timestampMs }
        return merged
    }

    private fun parseKrc(raw: String): List<LyricLine> {
        if (raw.indexOf('[') < 0 || raw.indexOf('<') < 0 || raw.indexOf(',') < 0) return emptyList()
        var offsetMs = 0L
        if (raw.contains("offset", ignoreCase = true)) {
            OFFSET_TAG_REGEX.find(raw)?.let { offsetMs = it.groupValues[1].toLongOrNull() ?: 0L }
        }

        val out = ArrayList<LyricLine>()
        for (line in raw.lineSequence()) {
            val trimmed = stripBom(line).trim()
            if (trimmed.isEmpty()) continue
            val m = YRC_LINE_REGEX.matchEntire(trimmed) ?: continue
            val rawStart = (m.groupValues[1].toLongOrNull() ?: continue).coerceAtLeast(0L)
            val lineStart = (rawStart - offsetMs).coerceAtLeast(0L)
            val lineDur = (m.groupValues[2].toLongOrNull() ?: 0L).coerceAtLeast(0L)
            val body = m.groupValues[3]
            var wm: MatchResult? = KRC_WORD_TAG_REGEX.find(body) ?: continue

            val words = ArrayList<LyricWord>(16)
            val textSb = StringBuilder()
            while (wm != null) {
                val cur = wm
                val nextWm = cur.next()
                val textStart = cur.range.last + 1
                val rawEnd = nextWm?.range?.first ?: body.length
                val ltIdx = body.indexOf('<', textStart)
                val textEnd = if (ltIdx in textStart until rawEnd) ltIdx else rawEnd
                val wText = if (textEnd > textStart) body.substring(textStart, textEnd) else ""
                if (wText.isNotEmpty()) {
                    val relOffset = cur.groupValues[1].toLongOrNull()?.coerceAtLeast(0L)
                    if (relOffset != null) {
                        val wDur = (cur.groupValues[2].toLongOrNull() ?: 0L).coerceAtLeast(1L)
                        words.add(LyricWord(startMs = lineStart + relOffset, durationMs = wDur, text = wText))
                        textSb.append(wText)
                    }
                }
                wm = nextWm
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
        if (raw.indexOf('[') < 0 || raw.indexOf('(') < 0 || raw.indexOf(',') < 0) return emptyList()
        var offsetMs = 0L
        if (raw.contains("offset", ignoreCase = true)) {
            OFFSET_TAG_REGEX.find(raw)?.let { offsetMs = it.groupValues[1].toLongOrNull() ?: 0L }
        }

        val out = ArrayList<LyricLine>()
        for (line in raw.lineSequence()) {
            val trimmed = stripBom(line).trim()
            if (trimmed.isEmpty()) continue
            val m = YRC_LINE_REGEX.matchEntire(trimmed) ?: continue
            val rawStart = (m.groupValues[1].toLongOrNull() ?: continue).coerceAtLeast(0L)
            val lineStart = (rawStart - offsetMs).coerceAtLeast(0L)
            val lineDur = (m.groupValues[2].toLongOrNull() ?: 0L).coerceAtLeast(0L)
            val body = m.groupValues[3]
            var wm: MatchResult? = QRC_WORD_TAG_REGEX.find(body) ?: continue

            val words = ArrayList<LyricWord>(16)
            val textSb = StringBuilder()
            var prevEnd = 0
            while (wm != null) {
                val cur = wm
                val wordStartIdx = cur.range.first
                val wText = if (wordStartIdx > prevEnd) body.substring(prevEnd, wordStartIdx) else ""
                prevEnd = cur.range.last + 1
                if (wText.isNotEmpty()) {
                    val rawWordStart = cur.groupValues[1].toLongOrNull()?.coerceAtLeast(0L)
                    if (rawWordStart != null) {
                        val wStart = (rawWordStart - offsetMs).coerceAtLeast(0L)
                        val wDur = (cur.groupValues[2].toLongOrNull() ?: 0L).coerceAtLeast(1L)
                        words.add(LyricWord(startMs = wStart, durationMs = wDur, text = wText))
                        textSb.append(wText)
                    }
                }
                wm = cur.next()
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
        var nonWsCount = 0
        for (i in 0 until input.length) {
            if (!input[i].isWhitespace()) nonWsCount++
        }
        if (nonWsCount < 4 || nonWsCount % 4 != 0) return null
        val out = ByteArray((nonWsCount * 3) / 4)
        var outIdx = 0
        var acc = 0
        var bits = 0
        for (i in 0 until input.length) {
            val ch = input[i]
            if (ch.isWhitespace()) continue
            if (ch == '=') break
            val code = ch.code
            if (code >= BASE64_DECODE_TABLE.size) return null
            val v = BASE64_DECODE_TABLE[code]
            if (v < 0) return null
            acc = (acc shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out[outIdx++] = ((acc ushr bits) and 0xFF).toByte()
            }
        }
        return if (outIdx == out.size) out else out.copyOf(outIdx)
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

    private data class MatchCandidate(
        val transIdx: Int,
        val lineIdx: Int,
        val diffMs: Long,
        val isLabel: Boolean
    )

    private fun mergeTranslations(
        lines: List<LyricLine>,
        transEntries: List<Pair<Long, String>>
    ): List<LyricLine> {
        if (transEntries.isEmpty() || lines.isEmpty()) return lines
        val validTrans = transEntries
            .map { (ts, text) -> ts to text.trim() }
            .filter { (_, text) -> text.isNotEmpty() && text != "//" && !isStrictNonLyricLabel(text) }
        if (validTrans.isEmpty()) return lines

        val strictLabels = BooleanArray(lines.size) { isStrictNonLyricLabel(lines[it].text) }
        val anyLabels = BooleanArray(lines.size) {
            strictLabels[it] || isBracketedSpeakerCandidate(lines[it].text)
        }
        val normalizedLines = Array(lines.size) { normalizeLabelComparison(lines[it].text) }
        val normalizedTrans = Array(validTrans.size) { normalizeLabelComparison(validTrans[it].second) }
        val assignedTrans = arrayOfNulls<String>(lines.size)
        val usedTrans = BooleanArray(validTrans.size)

        val linesByTs = LinkedHashMap<Long, MutableList<Int>>()
        for (i in lines.indices) {
            linesByTs.getOrPut(lines[i].timestampMs) { ArrayList(2) }.add(i)
        }
        val transByTs = HashMap<Long, MutableList<Int>>()
        for (i in validTrans.indices) {
            transByTs.getOrPut(validTrans[i].first) { ArrayList(2) }.add(i)
        }

        // Pass 1: Exact timestamp match onto non-label lines only
        for ((ts, lineIndices) in linesByTs) {
            val tIndices = transByTs[ts] ?: continue
            for (tIdx in tIndices) {
                val repeatsLabel = lineIndices.any { lIdx ->
                    anyLabels[lIdx] && normalizedTrans[tIdx] == normalizedLines[lIdx]
                }
                if (repeatsLabel) {
                    usedTrans[tIdx] = true
                }
            }

            val primaryIndices = lineIndices.filter { !anyLabels[it] }
            if (primaryIndices.isEmpty()) continue

            val remainingT = tIndices.filter { !usedTrans[it] }
            if (remainingT.isEmpty()) continue

            if (primaryIndices.size == 1) {
                assignedTrans[primaryIndices[0]] = remainingT.joinToString("\n") { validTrans[it].second }
                for (tIdx in remainingT) {
                    usedTrans[tIdx] = true
                }
            } else {
                val pairCount = minOf(primaryIndices.size, remainingT.size)
                for (k in 0 until pairCount) {
                    assignedTrans[primaryIndices[k]] = validTrans[remainingT[k]].second
                    usedTrans[remainingT[k]] = true
                }
                if (remainingT.size > primaryIndices.size) {
                    val lastPrimary = primaryIndices.last()
                    val combined = buildString {
                        append(assignedTrans[lastPrimary])
                        for (k in pairCount until remainingT.size) {
                            append('\n').append(validTrans[remainingT[k]].second)
                            usedTrans[remainingT[k]] = true
                        }
                    }
                    assignedTrans[lastPrimary] = combined
                }
            }
        }

        // Pass 2: Nearest match within tolerance, prioritizing non-label lines
        val candidates = ArrayList<MatchCandidate>()
        var windowStart = 0
        for (tIdx in validTrans.indices) {
            if (usedTrans[tIdx]) continue
            val tTime = validTrans[tIdx].first
            while (windowStart < lines.size && lines[windowStart].timestampMs < tTime - TRANSLATION_MATCH_TOLERANCE_MS) {
                windowStart++
            }
            var lIdx = windowStart
            while (lIdx < lines.size && lines[lIdx].timestampMs <= tTime + TRANSLATION_MATCH_TOLERANCE_MS) {
                if (assignedTrans[lIdx] == null && !strictLabels[lIdx]) {
                    val repeatsLabel = anyLabels[lIdx] && normalizedTrans[tIdx] == normalizedLines[lIdx]
                    if (!repeatsLabel) {
                        candidates.add(
                            MatchCandidate(
                                transIdx = tIdx,
                                lineIdx = lIdx,
                                diffMs = kotlin.math.abs(tTime - lines[lIdx].timestampMs),
                                isLabel = anyLabels[lIdx]
                            )
                        )
                    }
                }
                lIdx++
            }
        }

        if (candidates.isNotEmpty()) {
            candidates.sortWith(
                compareBy<MatchCandidate>(
                    { it.isLabel },
                    { it.diffMs },
                    { it.lineIdx },
                    { it.transIdx }
                )
            )
            for (cand in candidates) {
                if (!usedTrans[cand.transIdx] && assignedTrans[cand.lineIdx] == null) {
                    assignedTrans[cand.lineIdx] = validTrans[cand.transIdx].second
                    usedTrans[cand.transIdx] = true
                }
            }
        }

        return lines.mapIndexed { idx, line ->
            assignedTrans[idx]?.let { line.copy(translation = it) } ?: line
        }
    }

    private fun stripEnhancedTags(raw: String): String {
        return ENHANCED_WORD_TAG_REGEX.replace(raw, "").trim()
    }

    private fun extractSingleBracketedContent(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.length < 3) return null
        val open = trimmed.first()
        val close = when (open) {
            '(' -> ')'
            '（' -> '）'
            '[' -> ']'
            '【' -> '】'
            '「' -> '」'
            '『' -> '』'
            '〈' -> '〉'
            else -> return null
        }
        if (trimmed.last() != close) return null
        var depth = 0
        for (i in trimmed.indices) {
            when (trimmed[i]) {
                open -> depth++
                close -> {
                    depth--
                    if (depth == 0 && i != trimmed.lastIndex) return null
                    if (depth < 0) return null
                }
            }
        }
        if (depth != 0) return null
        return trimmed.substring(1, trimmed.lastIndex).trim().takeIf { it.isNotEmpty() }
    }

    private fun isTrailingColonSpeakerLabel(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        val last = trimmed.last()
        if (last != ':' && last != '：') return false
        val prefix = trimmed.dropLast(1).trim()
        if (prefix.isEmpty() || prefix.length > 40) return false
        if (prefix.any { it == '?' || it == '!' || it == '？' || it == '！' || it == '。' || it == ';' || it == '；' || it == '\n' }) {
            return false
        }
        val tokenCount = prefix.split(WHITESPACE_REGEX).count { it.isNotEmpty() }
        return tokenCount in 1..6
    }

    internal fun isCreditLineText(text: String): Boolean = isCreditLine(text)

    private fun isCreditLine(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        if (CREDIT_LINE_REGEX.matches(trimmed)) return true
        val inner = extractSingleBracketedContent(trimmed) ?: return false
        return CREDIT_LINE_REGEX.matches(inner)
    }

    private fun isStrictNonLyricLabel(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        if (isCreditLine(trimmed)) return true
        if (isTrailingColonSpeakerLabel(trimmed)) return true
        val inner = extractSingleBracketedContent(trimmed)?.trimEnd(':', '：')?.trim()
        return inner != null && STRICT_ROLE_OR_SECTION_REGEX.matches(inner)
    }

    private fun isBracketedSpeakerCandidate(text: String): Boolean {
        val inner = extractSingleBracketedContent(text) ?: return false
        if (isCreditLine(inner)) return false
        if (inner.length > 60) return false
        if (inner.any { it == '?' || it == '？' || it == '。' || it == ';' || it == '；' }) return false
        val tokenCount = inner.split(WHITESPACE_REGEX).count { it.isNotEmpty() }
        return tokenCount in 1..8
    }

    private fun normalizeLabelComparison(text: String): String {
        val unwrapped = extractSingleBracketedContent(text) ?: text.trim()
        return unwrapped
            .trimEnd(':', '：')
            .trim()
            .replace(WHITESPACE_REGEX, " ")
            .lowercase()
    }

    private fun isLikelyInlineTranslationPair(first: String, second: String): Boolean {
        return extractSingleBracketedContent(second) != null
    }

    private fun isFoldableSpeakerLabel(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        if (isCreditLine(trimmed)) return false
        return isTrailingColonSpeakerLabel(trimmed) ||
            isStrictNonLyricLabel(trimmed) ||
            isBracketedSpeakerCandidate(trimmed)
    }

    private fun foldSpeakerLabels(lines: List<LyricLine>): List<LyricLine> {
        if (lines.size < 2) return lines
        val out = ArrayList<LyricLine>(lines.size)
        var i = 0
        while (i < lines.size) {
            val first = lines[i]
            if (first.translation == null && first.speaker == null && isFoldableSpeakerLabel(first.text)) {
                val labelGroup = ArrayList<LyricLine>(2)
                labelGroup.add(first)
                var j = i + 1
                while (j < lines.size) {
                    val next = lines[j]
                    if (next.translation == null &&
                        next.speaker == null &&
                        isFoldableSpeakerLabel(next.text) &&
                        next.timestampMs - labelGroup.last().timestampMs <= SPEAKER_FOLD_WINDOW_MS
                    ) {
                        labelGroup.add(next)
                        j++
                    } else {
                        break
                    }
                }
                val target = lines.getOrNull(j)
                if (target != null &&
                    target.timestampMs - labelGroup.last().timestampMs <= SPEAKER_FOLD_WINDOW_MS &&
                    !isStrictNonLyricLabel(target.text) &&
                    (!isBracketedSpeakerCandidate(target.text) || target.translation != null)
                ) {
                    val combinedSpeaker = buildList {
                        for (lbl in labelGroup) {
                            add(lbl.text)
                        }
                        val existing = target.speaker?.takeIf { it.isNotBlank() }
                        if (existing != null) add(existing)
                    }.joinToString("\n")
                    out.add(target.copy(speaker = combinedSpeaker))
                    i = j + 1
                    continue
                }
            }
            out.add(first)
            i++
        }
        return out
    }

    private fun unescapeXml(value: String): String {
        if (!value.contains('&')) return value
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
        if (raw.contains("offset", ignoreCase = true)) {
            OFFSET_TAG_REGEX.find(raw)?.let { match ->
                offsetMs = match.groupValues[1].toLongOrNull() ?: 0L
            }
        }

        val entries = ArrayList<Pair<Long, String>>()
        for (line in raw.lineSequence()) {
            val trimmed = stripBom(line).trim()
            if (trimmed.isEmpty()) continue

            val firstMatch = TIME_TAG_REGEX.find(trimmed)
            if (firstMatch == null) {
                if (trimmed.startsWith("{")) {
                    parseNetEaseJsonCreditLine(trimmed, offsetMs)?.let { entries.add(it) }
                }
                continue
            }

            var lastMatch: MatchResult = firstMatch
            var count = 1
            while (true) {
                val next = lastMatch.next() ?: break
                lastMatch = next
                count++
            }
            val text = trimmed.substring(lastMatch.range.last + 1).trim()
            if (text.isEmpty()) continue

            if (count == 1) {
                val baseMs = parseTimeTagMillis(
                    firstMatch.groupValues[1],
                    firstMatch.groupValues[2],
                    firstMatch.groupValues.getOrNull(3).orEmpty()
                )
                entries.add((baseMs - offsetMs).coerceAtLeast(0L) to text)
            } else {
                var cur: MatchResult? = firstMatch
                while (cur != null) {
                    val baseMs = parseTimeTagMillis(
                        cur.groupValues[1],
                        cur.groupValues[2],
                        cur.groupValues.getOrNull(3).orEmpty()
                    )
                    entries.add((baseMs - offsetMs).coerceAtLeast(0L) to text)
                    cur = cur.next()
                }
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
