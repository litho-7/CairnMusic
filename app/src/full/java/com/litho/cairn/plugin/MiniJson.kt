package com.litho.cairn.plugin

/**
 * Pure-Kotlin, zero-dependency JSON parser and serializer for the `full` flavor.
 * Works identically on Android runtime and local JVM unit tests without `org.json` stubs.
 */
object MiniJson {

    sealed interface JsonValue

    data class JsonObj(val map: Map<String, JsonValue>) : JsonValue {
        operator fun get(key: String): JsonValue? = map[key]
        fun has(key: String): Boolean = map.containsKey(key)

        fun obj(key: String): JsonObj? = map[key] as? JsonObj
        fun arr(key: String): JsonArr? = map[key] as? JsonArr

        fun str(key: String): String? = when (val v = map[key]) {
            is JsonStr -> v.value
            is JsonNum -> v.raw
            is JsonBool -> v.value.toString()
            else -> null
        }

        fun strOrEmpty(key: String): String = str(key).orEmpty()

        fun long(key: String): Long? = when (val v = map[key]) {
            is JsonNum -> v.toLongOrNull()
            is JsonStr -> v.value.trim().toLongOrNull() ?: v.value.trim().toDoubleOrNull()?.toLong()
            else -> null
        }

        fun int(key: String): Int? = long(key)?.toInt()

        fun double(key: String): Double? = when (val v = map[key]) {
            is JsonNum -> v.toDoubleOrNull()
            is JsonStr -> v.value.trim().toDoubleOrNull()
            else -> null
        }

        fun bool(key: String): Boolean? = when (val v = map[key]) {
            is JsonBool -> v.value
            is JsonStr -> {
                val s = v.value.trim()
                when {
                    s.equals("true", ignoreCase = true) || s == "1" -> true
                    s.equals("false", ignoreCase = true) || s == "0" -> false
                    else -> null
                }
            }
            is JsonNum -> (v.toLongOrNull() ?: 0L) != 0L
            else -> null
        }
    }

    data class JsonArr(val items: List<JsonValue>) : JsonValue {
        val size: Int get() = items.size
        operator fun get(index: Int): JsonValue? = items.getOrNull(index)
        fun obj(index: Int): JsonObj? = items.getOrNull(index) as? JsonObj
        fun str(index: Int): String? = when (val v = items.getOrNull(index)) {
            is JsonStr -> v.value
            is JsonNum -> v.raw
            is JsonBool -> v.value.toString()
            else -> null
        }
    }

    data class JsonStr(val value: String) : JsonValue
    data class JsonNum(val raw: String) : JsonValue {
        fun toLongOrNull(): Long? = raw.toLongOrNull() ?: raw.toDoubleOrNull()?.toLong()
        fun toDoubleOrNull(): Double? = raw.toDoubleOrNull()
    }
    data class JsonBool(val value: Boolean) : JsonValue
    data object JsonNull : JsonValue

    fun parse(text: String): JsonValue? = runCatching {
        val parser = Parser(text)
        val value = parser.parseValue()
        parser.skipWhitespace()
        if (!parser.isEnd()) return@runCatching null
        value
    }.getOrNull()

    fun parseObject(text: String): JsonObj? = parse(text) as? JsonObj

    fun parseArray(text: String): JsonArr? = parse(text) as? JsonArr

    fun quote(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        appendEscaped(sb, value)
        sb.append('"')
        return sb.toString()
    }

    fun encode(value: Any?): String {
        val sb = StringBuilder()
        writeAny(sb, value)
        return sb.toString()
    }

    fun objOf(vararg pairs: Pair<String, Any?>): String = encode(linkedMapOf(*pairs))

    private fun writeAny(sb: StringBuilder, value: Any?) {
        when (value) {
            null, JsonNull -> sb.append("null")
            is Boolean -> sb.append(value)
            is JsonBool -> sb.append(value.value)
            is Int, is Long, is Short, is Byte -> sb.append(value.toLong())
            is Number -> {
                val d = value.toDouble()
                if (d.isNaN() || d.isInfinite()) sb.append("null") else sb.append(value.toString())
            }
            is JsonNum -> sb.append(value.raw)
            is String -> {
                sb.append('"')
                appendEscaped(sb, value)
                sb.append('"')
            }
            is JsonStr -> {
                sb.append('"')
                appendEscaped(sb, value.value)
                sb.append('"')
            }
            is JsonObj -> writeMap(sb, value.map)
            is JsonArr -> writeList(sb, value.items)
            is Map<*, *> -> writeMap(sb, value)
            is Iterable<*> -> writeList(sb, value)
            is Array<*> -> writeList(sb, value.asList())
            else -> {
                sb.append('"')
                appendEscaped(sb, value.toString())
                sb.append('"')
            }
        }
    }

    private fun writeMap(sb: StringBuilder, map: Map<*, *>) {
        sb.append('{')
        var first = true
        for ((k, v) in map) {
            if (k == null) continue
            if (!first) sb.append(',')
            first = false
            sb.append('"')
            appendEscaped(sb, k.toString())
            sb.append("\":")
            writeAny(sb, v)
        }
        sb.append('}')
    }

    private fun writeList(sb: StringBuilder, list: Iterable<*>) {
        sb.append('[')
        var first = true
        for (item in list) {
            if (!first) sb.append(',')
            first = false
            writeAny(sb, item)
        }
        sb.append(']')
    }

    private const val HEX_CHARS = "0123456789abcdef"

    private fun appendEscaped(sb: StringBuilder, s: String) {
        val len = s.length
        var start = 0
        for (i in 0 until len) {
            val ch = s[i]
            val esc: String? = when (ch) {
                '"' -> "\\\""
                '\\' -> "\\\\"
                '\b' -> "\\b"
                '\u000C' -> "\\f"
                '\n' -> "\\n"
                '\r' -> "\\r"
                '\t' -> "\\t"
                else -> null
            }
            if (esc != null) {
                if (i > start) sb.append(s, start, i)
                sb.append(esc)
                start = i + 1
            } else if (ch.code < 0x20) {
                if (i > start) sb.append(s, start, i)
                val c = ch.code
                sb.append("\\u00")
                sb.append(HEX_CHARS[(c ushr 4) and 0xF])
                sb.append(HEX_CHARS[c and 0xF])
                start = i + 1
            }
        }
        if (start == 0) {
            sb.append(s)
        } else if (start < len) {
            sb.append(s, start, len)
        }
    }

    private class Parser(private val input: String) {
        private var pos = 0
        private var depth = 0

        fun isEnd(): Boolean = pos >= input.length

        fun skipWhitespace() {
            while (pos < input.length && input[pos].isJsonSpace()) {
                pos++
            }
        }

        fun parseValue(): JsonValue {
            skipWhitespace()
            if (pos >= input.length) throw IllegalArgumentException("Unexpected end of JSON")
            return when (val ch = input[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> JsonStr(parseString())
                't' -> parseLiteral("true", JsonBool(true))
                'f' -> parseLiteral("false", JsonBool(false))
                'n' -> parseLiteral("null", JsonNull)
                '-', in '0'..'9' -> parseNumber()
                else -> throw IllegalArgumentException("Unexpected char '$ch' at $pos")
            }
        }

        private fun parseObject(): JsonObj {
            check(++depth <= MAX_DEPTH) { "JSON nesting depth exceeded" }
            pos++ // '{'
            skipWhitespace()
            val map = LinkedHashMap<String, JsonValue>()
            if (pos < input.length && input[pos] == '}') {
                pos++
                depth--
                return JsonObj(map)
            }
            while (true) {
                skipWhitespace()
                if (pos >= input.length || input[pos] != '"') {
                    throw IllegalArgumentException("Expected object key at $pos")
                }
                val key = parseString()
                skipWhitespace()
                if (pos >= input.length || input[pos] != ':') {
                    throw IllegalArgumentException("Expected ':' at $pos")
                }
                pos++
                map[key] = parseValue()
                skipWhitespace()
                if (pos >= input.length) throw IllegalArgumentException("Unterminated object")
                when (input[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        depth--
                        return JsonObj(map)
                    }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at $pos")
                }
            }
        }

        private fun parseArray(): JsonArr {
            check(++depth <= MAX_DEPTH) { "JSON nesting depth exceeded" }
            pos++ // '['
            skipWhitespace()
            val list = ArrayList<JsonValue>()
            if (pos < input.length && input[pos] == ']') {
                pos++
                depth--
                return JsonArr(list)
            }
            while (true) {
                list.add(parseValue())
                skipWhitespace()
                if (pos >= input.length) throw IllegalArgumentException("Unterminated array")
                when (input[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        depth--
                        return JsonArr(list)
                    }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at $pos")
                }
            }
        }

        private fun parseString(): String {
            pos++ // '"'
            val start = pos
            val len = input.length
            while (pos < len) {
                val ch = input[pos]
                if (ch == '"') {
                    val fast = input.substring(start, pos)
                    pos++
                    return fast
                }
                if (ch == '\\') break
                pos++
            }
            if (pos >= len) throw IllegalArgumentException("Unterminated string")

            val sb = StringBuilder(pos - start + 16)
            sb.append(input, start, pos)
            while (pos < len) {
                val ch = input[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= len) throw IllegalArgumentException("Unterminated escape")
                        when (val esc = input[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > len) throw IllegalArgumentException("Bad unicode escape")
                                val code = input.substring(pos, pos + 4).toInt(16)
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> sb.append(esc)
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            throw IllegalArgumentException("Unterminated string")
        }

        private fun parseLiteral(expected: String, value: JsonValue): JsonValue {
            if (!input.startsWith(expected, pos)) {
                throw IllegalArgumentException("Invalid literal at $pos")
            }
            pos += expected.length
            return value
        }

        private fun parseNumber(): JsonNum {
            val start = pos
            if (input[pos] == '-') pos++
            if (pos >= input.length || input[pos] !in '0'..'9') {
                throw IllegalArgumentException("Invalid number at $start")
            }
            while (pos < input.length && input[pos] in '0'..'9') pos++
            if (pos < input.length && input[pos] == '.') {
                pos++
                if (pos >= input.length || input[pos] !in '0'..'9') {
                    throw IllegalArgumentException("Invalid fraction at $pos")
                }
                while (pos < input.length && input[pos] in '0'..'9') pos++
            }
            if (pos < input.length && (input[pos] == 'e' || input[pos] == 'E')) {
                pos++
                if (pos < input.length && (input[pos] == '+' || input[pos] == '-')) pos++
                if (pos >= input.length || input[pos] !in '0'..'9') {
                    throw IllegalArgumentException("Invalid exponent at $pos")
                }
                while (pos < input.length && input[pos] in '0'..'9') pos++
            }
            return JsonNum(input.substring(start, pos))
        }

        private fun Char.isJsonSpace(): Boolean =
            this == ' ' || this == '\n' || this == '\r' || this == '\t'

        companion object {
            private const val MAX_DEPTH = 64
        }
    }
}
