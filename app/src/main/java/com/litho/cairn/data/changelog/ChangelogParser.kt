package com.litho.cairn.data.changelog

/**
 * Pure-Kotlin parser and version matcher for bundled `assets/changelog.json`.
 * Keeps parsing independent of Android framework stubs for fast JVM unit tests.
 */
object ChangelogParser {

    fun parse(json: String): List<ChangelogEntry> {
        val root = runCatching { MiniJsonReader(json).parseValue() }.getOrNull()
        val list = root as? List<*> ?: return emptyList()
        return list.mapNotNull { parseEntry(it) }
    }

    fun normalizeVersionName(versionName: String): String {
        val trimmed = versionName.trim()
        return trimmed.removeSuffix("-store").removeSuffix("-full").trim()
    }

    fun findForVersion(
        entries: List<ChangelogEntry>,
        versionCode: Int,
        versionName: String
    ): ChangelogEntry? {
        if (entries.isEmpty()) return null
        val normalized = normalizeVersionName(versionName)
        return entries.firstOrNull { it.versionCode > 0 && it.versionCode == versionCode }
            ?: entries.firstOrNull { normalizeVersionName(it.versionName) == normalized }
    }

    fun isCurrentVersion(
        entry: ChangelogEntry,
        currentVersionCode: Int,
        currentVersionName: String
    ): Boolean {
        if (entry.versionCode > 0 && entry.versionCode == currentVersionCode) return true
        return normalizeVersionName(entry.versionName) == normalizeVersionName(currentVersionName)
    }

    private fun parseEntry(raw: Any?): ChangelogEntry? {
        val obj = raw as? Map<*, *> ?: return null
        val versionName = (obj["versionName"] as? String)?.trim().orEmpty()
        if (versionName.isEmpty()) return null
        val versionCode = (obj["versionCode"] as? Number)?.toInt() ?: 0
        val date = (obj["date"] as? String)?.trim().orEmpty()
        val summary = (obj["summary"] as? String)?.trim().orEmpty()
        val highlights = parseStringList(obj["highlights"])
        val sections = (obj["sections"] as? List<*>)
            ?.mapNotNull { parseSection(it) }
            .orEmpty()
        return ChangelogEntry(
            versionName = versionName,
            versionCode = versionCode,
            date = date,
            summary = summary,
            highlights = highlights,
            sections = sections
        )
    }

    private fun parseSection(raw: Any?): ChangelogSection? {
        val obj = raw as? Map<*, *> ?: return null
        val type = ChangelogSectionType.fromWireKey(obj["type"] as? String)
        val title = (obj["title"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: type.defaultTitle
        val items = parseStringList(obj["items"])
        if (items.isEmpty()) return null
        return ChangelogSection(type = type, title = title, items = items)
    }

    private fun parseStringList(raw: Any?): List<String> {
        val list = raw as? List<*> ?: return emptyList()
        return list.mapNotNull { (it as? String)?.trim()?.takeIf { s -> s.isNotEmpty() } }
    }
}

/**
 * Parsed semantic version supporting optional pre-release channels (`alpha`, `beta`, `rc`).
 */
data class SemanticVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val prerelease: String = "",
    val prereleaseNumber: Int = 0
) : Comparable<SemanticVersion> {

    val channel: String get() = prerelease.ifEmpty { "stable" }

    val isPrerelease: Boolean get() = prerelease.isNotEmpty()

    override fun compareTo(other: SemanticVersion): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)
        val selfRank = channelRank(prerelease)
        val otherRank = channelRank(other.prerelease)
        if (selfRank != otherRank) return selfRank.compareTo(otherRank)
        return prereleaseNumber.compareTo(other.prereleaseNumber)
    }

    companion object {
        private val PATTERN = Regex("""^(\d+)\.(\d+)\.(\d+)(?:-(alpha|beta|rc)\.(\d+))?$""")

        fun parse(raw: String): SemanticVersion? {
            val normalized = ChangelogParser.normalizeVersionName(raw).lowercase()
            val match = PATTERN.matchEntire(normalized) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            val patch = match.groupValues[3].toIntOrNull() ?: return null
            val pre = match.groupValues[4]
            val preNum = match.groupValues[5].toIntOrNull() ?: 0
            return SemanticVersion(major, minor, patch, pre, preNum)
        }

        private fun channelRank(prerelease: String): Int = when (prerelease) {
            "alpha" -> 1
            "beta" -> 2
            "rc" -> 3
            "" -> 4
            else -> 0
        }
    }
}

/**
 * Pure decision helper determining whether to show the post-upgrade changelog dialog.
 */
object ChangelogUpgradePolicy {

    const val UNSET_VERSION_CODE = -1

    data class Decision(
        val entryToShow: ChangelogEntry?,
        val shouldPersistCurrent: Boolean
    )

    fun evaluate(
        entries: List<ChangelogEntry>,
        lastSeenVersionCode: Int,
        lastSeenVersionName: String?,
        currentVersionCode: Int,
        currentVersionName: String
    ): Decision {
        if (lastSeenVersionCode == UNSET_VERSION_CODE) {
            return Decision(entryToShow = null, shouldPersistCurrent = true)
        }
        val normalizedCurrent = ChangelogParser.normalizeVersionName(currentVersionName)
        val normalizedLast = lastSeenVersionName?.let(ChangelogParser::normalizeVersionName)
        val currentSemver = SemanticVersion.parse(normalizedCurrent)
        val lastSemver = normalizedLast?.let(SemanticVersion::parse)

        val upgraded = when {
            currentVersionCode > lastSeenVersionCode -> true
            currentVersionCode < lastSeenVersionCode -> false
            currentSemver != null && lastSemver != null -> currentSemver > lastSemver
            !normalizedLast.isNullOrEmpty() && normalizedLast != normalizedCurrent -> true
            else -> false
        }
        if (!upgraded) {
            return Decision(entryToShow = null, shouldPersistCurrent = false)
        }
        val entry = ChangelogParser.findForVersion(entries, currentVersionCode, currentVersionName)
        return Decision(
            entryToShow = entry,
            shouldPersistCurrent = entry == null
        )
    }
}

private class MiniJsonReader(private val input: String) {
    private var index = 0

    fun parseValue(): Any? {
        skipWhitespace()
        if (index >= input.length) return null
        return when (input[index]) {
            '{' -> parseObject()
            '[' -> parseArray()
            '"' -> parseString()
            't' -> consumeLiteral("true", true)
            'f' -> consumeLiteral("false", false)
            'n' -> consumeLiteral("null", null)
            '-', in '0'..'9' -> parseNumber()
            else -> throw IllegalArgumentException("Unexpected char '${input[index]}' at $index")
        }
    }

    private fun parseObject(): Map<String, Any?> {
        expect('{')
        skipWhitespace()
        val result = LinkedHashMap<String, Any?>()
        if (peek() == '}') {
            index++
            return result
        }
        while (index < input.length) {
            skipWhitespace()
            val key = parseString()
            skipWhitespace()
            expect(':')
            val value = parseValue()
            result[key] = value
            skipWhitespace()
            when (peek()) {
                ',' -> index++
                '}' -> {
                    index++
                    return result
                }
                else -> throw IllegalArgumentException("Expected ',' or '}' at $index")
            }
        }
        throw IllegalArgumentException("Unterminated object")
    }

    private fun parseArray(): List<Any?> {
        expect('[')
        skipWhitespace()
        val result = ArrayList<Any?>()
        if (peek() == ']') {
            index++
            return result
        }
        while (index < input.length) {
            result.add(parseValue())
            skipWhitespace()
            when (peek()) {
                ',' -> index++
                ']' -> {
                    index++
                    return result
                }
                else -> throw IllegalArgumentException("Expected ',' or ']' at $index")
            }
        }
        throw IllegalArgumentException("Unterminated array")
    }

    private fun parseString(): String {
        expect('"')
        val sb = StringBuilder()
        while (index < input.length) {
            val ch = input[index++]
            when (ch) {
                '"' -> return sb.toString()
                '\\' -> {
                    if (index >= input.length) throw IllegalArgumentException("Unterminated escape")
                    when (val esc = input[index++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (index + 4 > input.length) throw IllegalArgumentException("Invalid unicode escape")
                            val hex = input.substring(index, index + 4)
                            sb.append(hex.toInt(16).toChar())
                            index += 4
                        }
                        else -> sb.append(esc)
                    }
                }
                else -> sb.append(ch)
            }
        }
        throw IllegalArgumentException("Unterminated string")
    }

    private fun parseNumber(): Number {
        val start = index
        if (peek() == '-') index++
        while (index < input.length && input[index].isDigit()) index++
        var isFloating = false
        if (peek() == '.') {
            isFloating = true
            index++
            while (index < input.length && input[index].isDigit()) index++
        }
        if (peek() == 'e' || peek() == 'E') {
            isFloating = true
            index++
            if (peek() == '+' || peek() == '-') index++
            while (index < input.length && input[index].isDigit()) index++
        }
        val token = input.substring(start, index)
        return if (isFloating) token.toDouble() else token.toLong()
    }

    private fun consumeLiteral(literal: String, value: Any?): Any? {
        if (!input.startsWith(literal, index)) {
            throw IllegalArgumentException("Expected '$literal' at $index")
        }
        index += literal.length
        return value
    }

    private fun skipWhitespace() {
        while (index < input.length && input[index].isWhitespace()) index++
    }

    private fun expect(ch: Char) {
        if (index >= input.length || input[index] != ch) {
            throw IllegalArgumentException("Expected '$ch' at $index")
        }
        index++
    }

    private fun peek(): Char = if (index < input.length) input[index] else '\u0000'
}
