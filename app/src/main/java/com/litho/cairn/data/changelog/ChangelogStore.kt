package com.litho.cairn.data.changelog

import android.content.Context
import com.litho.cairn.BuildConfig

/**
 * Loads bundled release notes from assets and tracks the last seen app version.
 */
object ChangelogStore {

    private const val ASSET_FILE = "changelog.json"
    private const val PREFS_NAME = "cairn_changelog"
    private const val KEY_LAST_SEEN_VERSION_CODE = "last_seen_version_code"
    private const val KEY_LAST_SEEN_VERSION_NAME = "last_seen_version_name"

    @Volatile
    private var cachedEntries: List<ChangelogEntry>? = null

    fun loadEntries(context: Context): List<ChangelogEntry> {
        cachedEntries?.let { return it }
        val loaded = runCatching {
            context.assets.open(ASSET_FILE).bufferedReader(Charsets.UTF_8).use { reader ->
                ChangelogParser.parse(reader.readText())
            }
        }.getOrDefault(emptyList())
        cachedEntries = loaded
        return loaded
    }

    /**
     * Checks whether the current app launch represents an upgrade that should show
     * a concise release-notes preview dialog. Records the current version silently
     * on first install or when no matching entry exists.
     */
    fun resolveUpgradeEntryToShow(context: Context): ChangelogEntry? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastCode = prefs.getInt(KEY_LAST_SEEN_VERSION_CODE, ChangelogUpgradePolicy.UNSET_VERSION_CODE)
        val lastName = prefs.getString(KEY_LAST_SEEN_VERSION_NAME, null)
        val entries = loadEntries(context)

        val decision = ChangelogUpgradePolicy.evaluate(
            entries = entries,
            lastSeenVersionCode = lastCode,
            lastSeenVersionName = lastName,
            currentVersionCode = BuildConfig.VERSION_CODE,
            currentVersionName = BuildConfig.VERSION_NAME
        )
        if (decision.shouldPersistCurrent) {
            markCurrentVersionSeen(context)
        }
        return decision.entryToShow
    }

    fun hasSeenVersion(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).contains(KEY_LAST_SEEN_VERSION_CODE)

    fun markCurrentVersionSeen(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putInt(KEY_LAST_SEEN_VERSION_CODE, BuildConfig.VERSION_CODE)
            .putString(KEY_LAST_SEEN_VERSION_NAME, ChangelogParser.normalizeVersionName(BuildConfig.VERSION_NAME))
            .apply()
    }
}
