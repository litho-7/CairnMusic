package com.litho.cairn.data.repository

import android.icu.text.Transliterator
import android.os.Build
import androidx.annotation.RequiresApi
import java.text.Normalizer

/**
 * Pure-JVM index entry storing normalized pinyin forms for a single searchable field.
 * [fullU] is populated only when Han syllables contained umlaut-u (`v`), so users can match
 * either `lv`/`nv` or `lu`/`nu` without mutating English words such as "live".
 */
internal data class PinyinField(
    val full: String,
    val fullU: String?,
    val initials: String
) {
    fun matches(token: String): Boolean =
        full.contains(token) || (fullU != null && fullU.contains(token)) || initials.contains(token)

    fun isExact(compactQuery: String): Boolean =
        full == compactQuery || fullU == compactQuery || initials == compactQuery

    fun isPrefix(compactQuery: String): Boolean =
        full.startsWith(compactQuery) ||
            (fullU != null && fullU.startsWith(compactQuery)) ||
            initials.startsWith(compactQuery)
}

/**
 * Abstraction over Han-to-Latin conversion so [LocalTrackSearch] remains JVM-testable without
 * depending on Android framework stubs.
 */
internal fun interface PinyinConverter {
    fun transliterateHanRun(hanText: String): String
}

/**
 * Builds cached pinyin search keys for text containing CJK Unified Ideographs.
 * On Android 10+ (API 29+) uses the platform ICU `Han-Latin` transliterator with zero extra
 * dependencies and phrase-level polyphone handling (e.g. "音乐" -> "yin yue").
 * On older APIs or JVM environments without ICU, gracefully returns null keys so direct text
 * search continues unaffected.
 */
internal class PinyinMatcher(
    private val converter: PinyinConverter = SystemIcuPinyinConverter
) {
    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, PinyinField?>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PinyinField?>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    fun fieldFor(lowercasedText: String): PinyinField? {
        if (lowercasedText.isEmpty() || !containsHan(lowercasedText)) return null
        synchronized(cacheLock) {
            if (cache.containsKey(lowercasedText)) return cache[lowercasedText]
        }
        val computed = computeField(lowercasedText)
        synchronized(cacheLock) {
            cache[lowercasedText] = computed
        }
        return computed
    }

    private fun computeField(text: String): PinyinField? {
        val fullBuilder = StringBuilder(text.length * 3)
        val fullUBuilder = StringBuilder(text.length * 3)
        val initialsBuilder = StringBuilder(text.length)
        var hasUmlautU = false
        var hasHanSyllable = false

        var i = 0
        val n = text.length
        while (i < n) {
            val ch = text[i]
            if (isHanChar(ch)) {
                val start = i
                i++
                while (i < n && isHanChar(text[i])) i++
                val latin = converter.transliterateHanRun(text.substring(start, i))
                val normalized = normalizeLatinWithUmlautV(latin)
                var hasRunToken = false
                forEachToken(normalized) { token ->
                    hasRunToken = true
                    hasHanSyllable = true
                    fullBuilder.append(token)
                    if ('v' in token) {
                        hasUmlautU = true
                        fullUBuilder.append(token.replace('v', 'u'))
                    } else {
                        fullUBuilder.append(token)
                    }
                    initialsBuilder.append(token[0])
                }
                if (!hasRunToken) return null
            } else if (isAsciiAlphaNum(ch)) {
                val start = i
                i++
                while (i < n && isAsciiAlphaNum(text[i])) i++
                val token = text.substring(start, i)
                fullBuilder.append(token)
                fullUBuilder.append(token)
                initialsBuilder.append(token[0])
            } else {
                i++
            }
        }

        if (!hasHanSyllable || fullBuilder.isEmpty()) return null
        return PinyinField(
            full = fullBuilder.toString(),
            fullU = if (hasUmlautU) fullUBuilder.toString() else null,
            initials = initialsBuilder.toString()
        )
    }

    companion object {
        private const val MAX_CACHE_ENTRIES = 4096
        private val COMBINING_TONES = Regex("[\\u0300\\u0301\\u0304\\u030C]")
        private val COMBINING_MARKS = Regex("\\p{M}+")

        val Default = PinyinMatcher()

        internal fun containsHan(text: String): Boolean {
            for (i in 0 until text.length) {
                if (isHanChar(text[i])) return true
            }
            return false
        }

        private fun isHanChar(ch: Char): Boolean =
            ch in '\u3400'..'\u4DBF' ||
                ch in '\u4E00'..'\u9FFF' ||
                ch in '\uF900'..'\uFAFF'

        private fun isAsciiAlphaNum(ch: Char): Boolean =
            ch in 'a'..'z' || ch in '0'..'9'

        internal fun normalizeLatinWithUmlautV(raw: String): String {
            if (raw.isEmpty()) return ""
            val decomposed = Normalizer.normalize(raw.lowercase(), Normalizer.Form.NFD)
            val withoutTones = COMBINING_TONES.replace(decomposed, "")
            val withV = withoutTones.replace("u\u0308", "v")
            return COMBINING_MARKS.replace(withV, "")
        }

        private inline fun forEachToken(input: String, action: (String) -> Unit) {
            var i = 0
            val n = input.length
            while (i < n) {
                while (i < n && !isAsciiAlphaNum(input[i])) i++
                val start = i
                while (i < n && isAsciiAlphaNum(input[i])) i++
                if (i > start) action(input.substring(start, i))
            }
        }
    }
}

private object SystemIcuPinyinConverter : PinyinConverter {
    override fun transliterateHanRun(hanText: String): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Api29IcuTransliterator.transliterate(hanText)
        } else {
            ""
        }
    }
}

@RequiresApi(Build.VERSION_CODES.Q)
private object Api29IcuTransliterator {
    private val lock = Any()
    private var initialized = false
    private var transliterator: Transliterator? = null

    fun transliterate(hanText: String): String = synchronized(lock) {
        if (!initialized) {
            initialized = true
            transliterator = runCatching { Transliterator.getInstance("Han-Latin") }.getOrNull()
        }
        val instance = transliterator ?: return ""
        runCatching { instance.transliterate(hanText) }.getOrDefault("")
    }
}
