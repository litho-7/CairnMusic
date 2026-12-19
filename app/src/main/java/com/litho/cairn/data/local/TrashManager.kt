package com.litho.cairn.data.local

import android.content.Context
import com.litho.cairn.data.model.Track
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

data class TrashedTrack(
    val id: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val filePath: String?,
    val contentUri: String?,
    val deletedAtMs: Long
)

/**
 * Lightweight recoverable recycle bin for local tracks.
 * Moving a track to trash hides it from library scans without destroying the audio file,
 * enabling instant one-tap restoration or explicit permanent deletion.
 */
class TrashManager(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _items = MutableStateFlow(loadItems())
    val items: StateFlow<List<TrashedTrack>> = _items.asStateFlow()

    fun isTrashed(trackId: String, filePath: String? = null): Boolean {
        val list = _items.value
        if (list.isEmpty()) return false
        val normPath = filePath?.let { ScanPreferences.normalizeFolderPath(it).lowercase(Locale.ROOT) }
        return list.any { item ->
            item.id == trackId ||
                (!normPath.isNullOrEmpty() &&
                    !item.filePath.isNullOrEmpty() &&
                    ScanPreferences.normalizeFolderPath(item.filePath).lowercase(Locale.ROOT) == normPath)
        }
    }

    fun moveToTrash(track: Track): TrashedTrack {
        val entry = TrashedTrack(
            id = track.id,
            title = track.title,
            artist = track.artist,
            album = track.album,
            durationMs = track.durationMs,
            filePath = track.filePath,
            contentUri = track.contentUri,
            deletedAtMs = System.currentTimeMillis()
        )
        val updated = _items.value.filterNot { it.id == track.id } + entry
        saveItems(updated.sortedByDescending { it.deletedAtMs })
        return entry
    }

    fun restore(trackId: String): TrashedTrack? {
        val target = _items.value.firstOrNull { it.id == trackId } ?: return null
        saveItems(_items.value.filterNot { it.id == trackId })
        return target
    }

    fun restoreAll(): Int {
        val count = _items.value.size
        if (count > 0) {
            saveItems(emptyList())
        }
        return count
    }

    fun removeRecord(trackId: String) {
        val updated = _items.value.filterNot { it.id == trackId }
        if (updated.size != _items.value.size) {
            saveItems(updated)
        }
    }

    private fun saveItems(list: List<TrashedTrack>) {
        prefs.edit().putString(KEY_TRASH_ITEMS, encode(list)).apply()
        _items.value = list
    }

    private fun loadItems(): List<TrashedTrack> {
        val raw = prefs.getString(KEY_TRASH_ITEMS, null).orEmpty()
        if (raw.isBlank()) return emptyList()
        return decode(raw)
    }

    companion object {
        private const val PREFS_NAME = "cairn_trash_prefs"
        private const val KEY_TRASH_ITEMS = "trashed_tracks_v1"

        private fun encode(list: List<TrashedTrack>): String = buildString {
            for (item in list) {
                append(esc(item.id)).append('\t')
                append(esc(item.title)).append('\t')
                append(esc(item.artist)).append('\t')
                append(esc(item.album)).append('\t')
                append(item.durationMs).append('\t')
                append(esc(item.filePath.orEmpty())).append('\t')
                append(esc(item.contentUri.orEmpty())).append('\t')
                append(item.deletedAtMs).append('\n')
            }
        }

        private fun decode(raw: String): List<TrashedTrack> {
            val out = ArrayList<TrashedTrack>()
            for (line in raw.lineSequence()) {
                if (line.isBlank()) continue
                val parts = line.split('\t')
                if (parts.size < 8) continue
                out.add(
                    TrashedTrack(
                        id = unesc(parts[0]),
                        title = unesc(parts[1]),
                        artist = unesc(parts[2]),
                        album = unesc(parts[3]),
                        durationMs = parts[4].toLongOrNull() ?: 0L,
                        filePath = unesc(parts[5]).ifEmpty { null },
                        contentUri = unesc(parts[6]).ifEmpty { null },
                        deletedAtMs = parts[7].toLongOrNull() ?: 0L
                    )
                )
            }
            return out.sortedByDescending { it.deletedAtMs }
        }

        private fun esc(s: String): String =
            s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r")

        private fun unesc(s: String): String = buildString(s.length) {
            var i = 0
            while (i < s.length) {
                val ch = s[i]
                if (ch == '\\' && i + 1 < s.length) {
                    when (val n = s[i + 1]) {
                        '\\' -> append('\\')
                        't' -> append('\t')
                        'n' -> append('\n')
                        'r' -> append('\r')
                        else -> append(n)
                    }
                    i += 2
                } else {
                    append(ch)
                    i++
                }
            }
        }
    }
}
