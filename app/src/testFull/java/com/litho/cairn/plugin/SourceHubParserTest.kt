package com.litho.cairn.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceHubParserTest {

    @Test
    fun normalizesGithubRepoUrlsAndDetectsDirectJs() {
        assertTrue(SourceHubParser.isDirectJsUrl("https://cdn.example.com/alpha/latest.js?t=1"))
        assertFalse(SourceHubParser.isDirectJsUrl("https://github.com/example-org/sample-source-hub"))

        assertEquals(
            listOf(
                "https://raw.githubusercontent.com/example-org/sample-source-hub/main/README.md",
                "https://raw.githubusercontent.com/example-org/sample-source-hub/master/README.md"
            ),
            SourceHubParser.normalizeRepoFetchUrls("https://github.com/example-org/sample-source-hub")
        )
        assertEquals(
            listOf("https://raw.githubusercontent.com/owner/repo/dev/docs/README.md"),
            SourceHubParser.normalizeRepoFetchUrls("https://github.com/owner/repo/tree/dev/docs")
        )
        assertTrue(SourceHubParser.normalizeRepoFetchUrls("http://127.0.0.1/repo.json").isEmpty())
    }

    @Test
    fun parsesJsonAndMarkdownSourceHubCatalogsSafely() {
        val baseUrl = "https://example.com/hub/sources.json"
        val jsonCatalog = SourceHubParser.parseCatalog(
            """
            {
              "title": "社区汇总仓库",
              "sources": [
                {
                  "name": "测试聚合源",
                  "url": "./dist/all.js",
                  "version": "1.2.0",
                  "author": "Community",
                  "platforms": ["wy", "tx", "kw"]
                },
                {
                  "name": "内网拦截源",
                  "url": "http://127.0.0.1/bad.js"
                }
              ]
            }
            """.trimIndent(),
            baseUrl
        )
        assertEquals("社区汇总仓库", jsonCatalog.title)
        assertEquals(1, jsonCatalog.sources.size)
        assertEquals("https://example.com/hub/dist/all.js", jsonCatalog.sources[0].url)
        assertEquals(listOf("wy", "tx", "kw"), jsonCatalog.sources[0].platforms)

        val markdown = """
            # 示例音源聚合仓库
            | 名称 | 链接 |
            | --- | --- |
            | 示例源甲 | [latest.js](https://raw.githubusercontent.com/example-org/sample-source-hub/main/alpha/latest.js) |
            | 示例源乙 | https://proxy.example.com/https://raw.githubusercontent.com/example-org/sample-source-hub/main/beta/latest.js |
            - [示例源丙](./gamma/latest.js)
            - [恶意本地](http://localhost/evil.js)
        """.trimIndent()
        val mdCatalog = SourceHubParser.parseCatalog(
            markdown,
            "https://raw.githubusercontent.com/example-org/sample-source-hub/main/README.md"
        )
        assertEquals("示例音源聚合仓库", mdCatalog.title)
        assertEquals(3, mdCatalog.sources.size)
        assertEquals("示例源甲", mdCatalog.sources[0].name)
        assertEquals("示例源乙", mdCatalog.sources[1].name)
        assertEquals("https://raw.githubusercontent.com/example-org/sample-source-hub/main/beta/latest.js", mdCatalog.sources[1].url)
        assertEquals("示例源丙", mdCatalog.sources[2].name)
        assertEquals("https://raw.githubusercontent.com/example-org/sample-source-hub/main/gamma/latest.js", mdCatalog.sources[2].url)
        assertNull(SourceHubParser.resolveScriptUrl(baseUrl, "file:///etc/passwd"))
    }
}
