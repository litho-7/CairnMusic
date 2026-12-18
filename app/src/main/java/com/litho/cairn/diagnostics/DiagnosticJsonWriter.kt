package com.litho.cairn.diagnostics

/**
 * Minimal pure-Kotlin JSON writer with RFC 8259 string escaping and 2-space pretty printing.
 * Avoids Android `org.json.JSONObject` dependencies so formatters run cleanly on pure JVM tests.
 */
class DiagnosticJsonWriter(private val indentUnit: String = "  ") {

    private val sb = StringBuilder(2048)

    fun buildObject(block: ObjectBuilder.() -> Unit): String {
        sb.setLength(0)
        writeObject(0, block)
        sb.append('\n')
        return sb.toString()
    }

    private fun writeObject(depth: Int, block: ObjectBuilder.() -> Unit) {
        sb.append('{')
        val builder = ObjectBuilder(depth + 1)
        builder.block()
        if (builder.hasEntries) {
            sb.append('\n')
            indent(depth)
        }
        sb.append('}')
    }

    private fun writeArray(depth: Int, block: ArrayBuilder.() -> Unit) {
        sb.append('[')
        val builder = ArrayBuilder(depth + 1)
        builder.block()
        if (builder.hasEntries) {
            sb.append('\n')
            indent(depth)
        }
        sb.append(']')
    }

    private fun indent(depth: Int) {
        repeat(depth) { sb.append(indentUnit) }
    }

    private fun appendEscapedString(value: String) {
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append("\\u")
                        sb.append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
    }

    inner class ObjectBuilder(private val depth: Int) {
        internal var hasEntries = false

        private fun prepareField(key: String) {
            if (hasEntries) sb.append(',')
            sb.append('\n')
            indent(depth)
            appendEscapedString(key)
            sb.append(": ")
            hasEntries = true
        }

        fun field(key: String, value: String?) {
            prepareField(key)
            if (value == null) sb.append("null") else appendEscapedString(value)
        }

        fun field(key: String, value: Number) {
            prepareField(key)
            sb.append(value.toString())
        }

        fun field(key: String, value: Boolean) {
            prepareField(key)
            sb.append(if (value) "true" else "false")
        }

        fun obj(key: String, block: ObjectBuilder.() -> Unit) {
            prepareField(key)
            writeObject(depth, block)
        }

        fun array(key: String, block: ArrayBuilder.() -> Unit) {
            prepareField(key)
            writeArray(depth, block)
        }

        fun stringMap(key: String, map: Map<String, String>) {
            obj(key) {
                for ((k, v) in map) {
                    field(k, v)
                }
            }
        }

        fun stringList(key: String, items: List<String>) {
            array(key) {
                for (item in items) {
                    value(item)
                }
            }
        }
    }

    inner class ArrayBuilder(private val depth: Int) {
        internal var hasEntries = false

        private fun prepareElement() {
            if (hasEntries) sb.append(',')
            sb.append('\n')
            indent(depth)
            hasEntries = true
        }

        fun value(value: String?) {
            prepareElement()
            if (value == null) sb.append("null") else appendEscapedString(value)
        }

        fun obj(block: ObjectBuilder.() -> Unit) {
            prepareElement()
            writeObject(depth, block)
        }
    }
}
