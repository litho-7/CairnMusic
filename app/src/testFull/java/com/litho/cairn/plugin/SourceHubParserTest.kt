package com.litho.cairn.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SourceHubParserTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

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

    @Test
    fun deduplicatesMirrorsBackupLinksAndTableRowAlternativesWhilePreservingBackups() {
        val baseUrl = "https://raw.githubusercontent.com/example-org/hub/main/README.md"
        val markdown = """
            # LX 音源汇总
            | 名称 | 线路 |
            | --- | --- |
            | 野花音源 | [GitHub](https://raw.githubusercontent.com/example-org/wildflower/main/wildflower.js) / [jsDelivr](https://fastly.jsdelivr.net/gh/example-org/wildflower@main/wildflower.js) / [备用线路](https://cdn.example.net/backup/wf.js) |
            | 野花音源（备用） | https://ghproxy.com/https://raw.githubusercontent.com/example-org/wildflower/refs/heads/main/wildflower.js |
            - 星海音源：[主链](https://raw.githubusercontent.com/example-org/star/main/star.js) [镜像](https://raw.gitmirror.com/example-org/star/main/star.js)
            - 独立音源：https://other.example.org/independent.js
        """.trimIndent()

        val catalog = SourceHubParser.parseCatalog(markdown, baseUrl)
        assertEquals(3, catalog.sources.size)
        assertTrue("Expected duplicates merged", catalog.deduplicatedCount >= 4)

        val wildflower = catalog.sources[0]
        assertEquals("野花音源", wildflower.name)
        assertEquals("https://raw.githubusercontent.com/example-org/wildflower/main/wildflower.js", wildflower.url)
        assertTrue(wildflower.backupUrls.contains("https://fastly.jsdelivr.net/gh/example-org/wildflower@main/wildflower.js"))
        assertTrue(wildflower.backupUrls.contains("https://cdn.example.net/backup/wf.js"))
        assertTrue(wildflower.backupUrls.any { it.contains("ghproxy.com") })

        val star = catalog.sources[1]
        assertEquals("星海音源", star.name)
        assertEquals(2, star.allUrls.size)

        val independent = catalog.sources[2]
        assertEquals("独立音源", independent.name)
        assertEquals(1, independent.allUrls.size)
    }

    @Test
    fun deduplicatesJsonBackupEntriesAndMergesMetadata() {
        val json = """
            {
              "title": "聚合源",
              "sources": [
                {
                  "name": "清风音源",
                  "url": "https://raw.githubusercontent.com/org/qingfeng/main/qf.js",
                  "version": "2.0.0",
                  "platforms": ["wy", "tx"]
                },
                {
                  "name": "清风音源（备用线路）",
                  "url": "https://cdn.jsdelivr.net/gh/org/qingfeng@main/qf.js",
                  "author": "QFTeam",
                  "platforms": ["tx", "kw"],
                  "backupUrls": ["https://mirror.example.org/qf.js"]
                },
                {
                  "name": "落雪自建源",
                  "url": "https://music.example.org/custom.js"
                }
              ]
            }
        """.trimIndent()

        val catalog = SourceHubParser.parseCatalog(json, "https://example.com/hub.json")
        assertEquals(2, catalog.sources.size)
        assertEquals(1, catalog.deduplicatedCount)

        val qf = catalog.sources[0]
        assertEquals("清风音源", qf.name)
        assertEquals("2.0.0", qf.version)
        assertEquals("QFTeam", qf.author)
        assertEquals(listOf("wy", "tx", "kw"), qf.platforms)
        assertEquals(3, qf.allUrls.size)
    }

    @Test
    fun persistsAndReadsSourceHubCatalogCacheWithFreshnessAndDeletion() {
        var nowMs = 1_798_000_000_000L
        val cacheDir = tempFolder.newFolder("hub_cache")
        val cache = SourceHubCatalogCache(
            cacheDir = cacheDir,
            freshTtlMs = 30L * 60L * 1000L,
            clockMs = { nowMs }
        )
        val repoUrl = "https://github.com/example-org/hub"
        assertNull(cache.read(repoUrl))

        val original = RemoteSourceHubCatalog(
            title = "示例汇总仓库",
            description = "测试描述",
            sources = listOf(
                RemoteLxSource(
                    name = "野花音源",
                    url = "https://raw.githubusercontent.com/example-org/wf/main/wf.js",
                    version = "1.5.0",
                    author = "AuthorA",
                    platforms = listOf("wy", "tx"),
                    backupUrls = listOf("https://fastly.jsdelivr.net/gh/example-org/wf@main/wf.js")
                )
            ),
            deduplicatedCount = 2
        )

        val written = cache.write(repoUrl, original)
        assertEquals(nowMs, written.fetchedAtMs)

        // Read back with case-insensitive / trimmed URL matching
        val loaded = cache.read("  HTTPS://GITHUB.COM/example-org/hub  ")
        assertNotNull(loaded)
        assertEquals(original, loaded!!.catalog)
        assertTrue(cache.isFresh(loaded))
        assertEquals("刚刚", cache.formatAge(loaded.fetchedAtMs))

        // Advance 10 minutes -> still fresh
        nowMs += 10L * 60L * 1000L
        assertTrue(cache.isFresh(loaded))
        assertEquals("10 分钟前", cache.formatAge(loaded.fetchedAtMs))

        // Advance past 30 minutes -> stale, still readable for offline fallback
        nowMs += 25L * 60L * 1000L
        assertFalse(cache.isFresh(loaded))
        assertNotNull(cache.read(repoUrl))

        // Delete removes cache entry cleanly
        cache.delete(repoUrl)
        assertNull(cache.read(repoUrl))
    }

    @Test
    fun canonicalUrlKeyPreservesDistinctQueryIdsWhileIgnoringCacheBusters() {
        val k1 = SourceHubParser.canonicalUrlKey("https://cdn.example.com/get.js?id=fish&t=111")
        val k2 = SourceHubParser.canonicalUrlKey("https://cdn.example.com/get.js?id=fish&t=222")
        val k3 = SourceHubParser.canonicalUrlKey("https://cdn.example.com/get.js?id=star&t=111")
        assertEquals(k1, k2)
        assertFalse(k1 == k3)
    }

    @Test
    fun unwrapsSchemelessProxyPathsAndDeduplicatesRawAndProxyMirrors() {
        val direct = "https://raw.githubusercontent.com/example-org/lx-source/main/fish/latest.js"
        val schemelessProxy = "https://gh-proxy.org/raw.githubusercontent.com/example-org/lx-source/main/fish/latest.js"
        val schemedProxy = "https://ghproxy.net/https://raw.githubusercontent.com/example-org/lx-source/main/fish/latest.js"

        assertEquals(direct, SourceHubParser.unwrapProxyUrl(direct))
        assertEquals(direct, SourceHubParser.unwrapProxyUrl(schemelessProxy))
        assertEquals(direct, SourceHubParser.unwrapProxyUrl(schemedProxy))
        assertEquals(SourceHubParser.canonicalUrlKey(direct), SourceHubParser.canonicalUrlKey(schemelessProxy))
        assertEquals(SourceHubParser.canonicalUrlKey(direct), SourceHubParser.canonicalUrlKey(schemedProxy))

        val markdown = """
            # 示例源汇总
            - fish：[直链]($direct) / [加速代理]($schemelessProxy)
        """.trimIndent()
        val catalog = SourceHubParser.parseCatalog(
            markdown,
            "https://raw.githubusercontent.com/example-org/lx-source/main/README.md"
        )
        assertEquals(1, catalog.sources.size)
        assertEquals(direct, catalog.sources[0].url)
        assertTrue(catalog.sources[0].backupUrls.contains(schemelessProxy))
    }
}
