package com.litho.cairn.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MiniJsonTest {

    @Test
    fun parsesNestedObjectsArraysPrimitivesAndEscapes() {
        val raw = """
            {
              "name": "Cairn \"LX\"\n\u4e2d\u6587",
              "count": 42,
              "ratio": 3.5,
              "ok": true,
              "empty": null,
              "items": [1, "two", false, {"nested": "yes"}]
            }
        """.trimIndent()

        val obj = MiniJson.parseObject(raw)
        assertNotNull(obj)
        assertEquals("Cairn \"LX\"\n中文", obj!!.str("name"))
        assertEquals(42, obj.int("count"))
        assertEquals(3.5, obj.double("ratio") ?: 0.0, 1e-6)
        assertEquals(true, obj.bool("ok"))
        assertNull(obj.str("empty"))

        val items = obj.arr("items")
        assertNotNull(items)
        assertEquals(4, items!!.size)
        assertEquals("two", items.str(1))
        assertEquals("yes", items.obj(3)?.str("nested"))
    }

    @Test
    fun encodesRoundTripAndRejectsMalformedJson() {
        val encoded = MiniJson.encode(
            linkedMapOf(
                "source" to "wy",
                "tags" to listOf("128k", "320k", "flac"),
                "active" to true
            )
        )
        val parsed = MiniJson.parseObject(encoded)
        assertNotNull(parsed)
        assertEquals("wy", parsed!!.str("source"))
        assertEquals("320k", parsed.arr("tags")?.str(1))
        assertTrue(parsed.bool("active") == true)

        assertNull(MiniJson.parse("{unterminated"))
        assertNull(MiniJson.parse("{\"a\":1} trailing"))
    }
}
