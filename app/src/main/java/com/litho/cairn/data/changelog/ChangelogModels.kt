package com.litho.cairn.data.changelog

/**
 * Category for a group of changelog items within a release.
 */
enum class ChangelogSectionType(val wireKey: String, val defaultTitle: String) {
    ADDED("added", "新增功能"),
    IMPROVED("improved", "体验优化"),
    FIXED("fixed", "问题修复"),
    OTHER("other", "其他");

    companion object {
        fun fromWireKey(key: String?): ChangelogSectionType {
            val normalized = key?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.wireKey == normalized } ?: OTHER
        }
    }
}

/**
 * Categorized section inside a single release entry.
 */
data class ChangelogSection(
    val type: ChangelogSectionType,
    val title: String,
    val items: List<String>
)

/**
 * Structured release notes for one application version.
 */
data class ChangelogEntry(
    val versionName: String,
    val versionCode: Int,
    val date: String,
    val summary: String,
    val highlights: List<String>,
    val sections: List<ChangelogSection>
) {
    /**
     * Returns concise highlights for the post-upgrade preview dialog.
     * Falls back to the first items across [sections] when [highlights] is empty.
     */
    fun previewHighlights(maxCount: Int = 4): List<String> {
        if (maxCount <= 0) return emptyList()
        if (highlights.isNotEmpty()) return highlights.take(maxCount)
        return sections.asSequence()
            .flatMap { it.items.asSequence() }
            .take(maxCount)
            .toList()
    }
}
