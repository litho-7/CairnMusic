package com.litho.cairn.data.changelog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChangelogParserTest {

    private val sampleJson = """
        [
          {
            "versionName": "1.1.0",
            "versionCode": 2,
            "date": "2027-01-15",
            "summary": "新增应用内更新日志与多项稳定性修复。",
            "highlights": ["新增更新日志弹窗", "支持完整历史查看"],
            "sections": [
              {
                "type": "added",
                "title": "新增功能",
                "items": ["应用内更新日志 \"预览\" 弹窗", "独立更新日志页面"]
              },
              {
                "type": "fixed",
                "items": ["修复某些设备上的列表滚动问题"]
              }
            ]
          },
          {
            "versionName": "1.0.0",
            "versionCode": 1,
            "date": "2026-12-31",
            "summary": "首个正式版本。",
            "highlights": [],
            "sections": [
              {
                "type": "added",
                "title": "新增功能",
                "items": ["本地播放", "动态主题", "多格式歌词", "配置备份", "崩溃诊断"]
              }
            ]
          }
        ]
    """.trimIndent()

    @Test
    fun parseReadsEntriesSectionsAndEscapes() {
        val entries = ChangelogParser.parse(sampleJson)
        assertEquals(2, entries.size)

        val latest = entries[0]
        assertEquals("1.1.0", latest.versionName)
        assertEquals(2, latest.versionCode)
        assertEquals("2027-01-15", latest.date)
        assertEquals(listOf("新增更新日志弹窗", "支持完整历史查看"), latest.highlights)
        assertEquals(2, latest.sections.size)
        assertEquals(ChangelogSectionType.ADDED, latest.sections[0].type)
        assertEquals("应用内更新日志 \"预览\" 弹窗", latest.sections[0].items[0])
        assertEquals(ChangelogSectionType.FIXED, latest.sections[1].type)
        assertEquals("问题修复", latest.sections[1].title)
    }

    @Test
    fun previewHighlightsFallsBackToSectionItems() {
        val entries = ChangelogParser.parse(sampleJson)
        val first = entries[1]
        assertEquals(listOf("本地播放", "动态主题", "多格式歌词"), first.previewHighlights(maxCount = 3))
    }

    @Test
    fun normalizeAndMatchStripsFlavorSuffix() {
        val entries = ChangelogParser.parse(sampleJson)
        val matched = ChangelogParser.findForVersion(entries, versionCode = 99, versionName = "1.0.0-store")
        assertNotNull(matched)
        assertEquals("1.0.0", matched?.versionName)
        assertTrue(ChangelogParser.isCurrentVersion(matched!!, currentVersionCode = 1, currentVersionName = "1.0.0-store"))
    }

    @Test
    fun upgradePolicyRecordsSilentlyOnFreshInstall() {
        val entries = ChangelogParser.parse(sampleJson)
        val decision = ChangelogUpgradePolicy.evaluate(
            entries = entries,
            lastSeenVersionCode = ChangelogUpgradePolicy.UNSET_VERSION_CODE,
            lastSeenVersionName = null,
            currentVersionCode = 2,
            currentVersionName = "1.1.0"
        )
        assertNull(decision.entryToShow)
        assertTrue(decision.shouldPersistCurrent)
    }

    @Test
    fun upgradePolicyShowsDialogWhenVersionCodeIncreases() {
        val entries = ChangelogParser.parse(sampleJson)
        val decision = ChangelogUpgradePolicy.evaluate(
            entries = entries,
            lastSeenVersionCode = 1,
            lastSeenVersionName = "1.0.0",
            currentVersionCode = 2,
            currentVersionName = "1.1.0-store"
        )
        assertNotNull(decision.entryToShow)
        assertEquals("1.1.0", decision.entryToShow?.versionName)
        assertFalse(decision.shouldPersistCurrent)
    }

    @Test
    fun upgradePolicySkipsWhenAlreadySeen() {
        val entries = ChangelogParser.parse(sampleJson)
        val decision = ChangelogUpgradePolicy.evaluate(
            entries = entries,
            lastSeenVersionCode = 2,
            lastSeenVersionName = "1.1.0",
            currentVersionCode = 2,
            currentVersionName = "1.1.0-store"
        )
        assertNull(decision.entryToShow)
        assertFalse(decision.shouldPersistCurrent)
    }

    @Test
    fun semanticVersionOrdersPrereleasesBeforeStable() {
        val alpha1 = SemanticVersion.parse("1.1.0-alpha.1")!!
        val beta1 = SemanticVersion.parse("1.1.0-beta.1-store")!!
        val beta2 = SemanticVersion.parse("1.1.0-beta.2")!!
        val rc1 = SemanticVersion.parse("1.1.0-rc.1")!!
        val stable = SemanticVersion.parse("1.1.0-full")!!

        assertTrue(alpha1 < beta1)
        assertTrue(beta1 < beta2)
        assertTrue(beta2 < rc1)
        assertTrue(rc1 < stable)
        assertEquals("beta", beta1.channel)
        assertTrue(beta1.isPrerelease)
        assertEquals("stable", stable.channel)
        assertFalse(stable.isPrerelease)
    }

    @Test
    fun upgradePolicyDetectsPrereleaseToStableUpgrade() {
        val preReleaseJson = """
            [
              {
                "versionName": "1.1.0",
                "versionCode": 1010099,
                "date": "2027-02-01",
                "summary": "正式版发布",
                "highlights": ["稳定版本"],
                "sections": []
              }
            ]
        """.trimIndent()
        val entries = ChangelogParser.parse(preReleaseJson)
        val decision = ChangelogUpgradePolicy.evaluate(
            entries = entries,
            lastSeenVersionCode = 1010030,
            lastSeenVersionName = "1.1.0-beta.1-store",
            currentVersionCode = 1010099,
            currentVersionName = "1.1.0-store"
        )
        assertNotNull(decision.entryToShow)
        assertEquals("1.1.0", decision.entryToShow?.versionName)
    }
}
