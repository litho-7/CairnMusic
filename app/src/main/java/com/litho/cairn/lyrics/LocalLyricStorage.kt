package com.litho.cairn.lyrics

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import com.litho.cairn.BuildConfig
import com.litho.cairn.data.model.Track
import com.litho.cairn.diagnostics.CairnLogger
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/**
 * Persists SAF directory grants (for reading sidecar `.yrc` / `.lrc` / `.qrc` / `.krc` files under
 * Android 11+ Scoped Storage) and manually imported per-track lyric files.
 */
class LocalLyricStorage(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val importedDir = File(appContext.filesDir, IMPORTED_DIR_NAME)

    fun hasAllFilesAccess(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()
    }

    fun supportsAllFilesAccessRequest(): Boolean {
        return BuildConfig.IS_FULL && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    }

    fun hasAnySidecarAccess(): Boolean {
        return hasAllFilesAccess() || getAuthorizedTreeUris().isNotEmpty()
    }

    fun getAuthorizedTreeUris(): List<Uri> {
        val raw = prefs.getStringSet(KEY_TREE_URIS, emptySet()).orEmpty()
        if (raw.isEmpty()) return emptyList()
        val persistedSet = appContext.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }
            .map { it.uri.toString() }
            .toHashSet()
        val valid = ArrayList<Uri>(raw.size)
        val stale = ArrayList<String>()
        for (uriStr in raw) {
            if (uriStr in persistedSet) {
                valid.add(Uri.parse(uriStr))
            } else {
                stale.add(uriStr)
            }
        }
        if (stale.isNotEmpty()) {
            val remaining = raw.toMutableSet().apply { removeAll(stale.toSet()) }
            prefs.edit().putStringSet(KEY_TREE_URIS, remaining).apply()
        }
        return valid
    }

    fun addAuthorizedTreeUri(uri: Uri): Boolean {
        runCatching {
            appContext.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }.onFailure {
            CairnLogger.w(TAG, "Failed to persist SAF tree permission for $uri", it)
            return false
        }
        val current = prefs.getStringSet(KEY_TREE_URIS, emptySet()).orEmpty().toMutableSet()
        current.add(uri.toString())
        prefs.edit().putStringSet(KEY_TREE_URIS, current).apply()
        return true
    }

    fun removeAuthorizedTreeUri(uri: Uri) {
        val target = uri.toString()
        runCatching {
            appContext.contentResolver.releasePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        val current = prefs.getStringSet(KEY_TREE_URIS, emptySet()).orEmpty().toMutableSet()
        if (current.remove(target)) {
            if (current.isEmpty()) {
                prefs.edit().remove(KEY_TREE_URIS).apply()
            } else {
                prefs.edit().putStringSet(KEY_TREE_URIS, current).apply()
            }
        }
    }

    fun clearAuthorizedTreeUris() {
        val current = prefs.getStringSet(KEY_TREE_URIS, emptySet()).orEmpty()
        for (uriStr in current) {
            runCatching {
                appContext.contentResolver.releasePersistableUriPermission(
                    Uri.parse(uriStr),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
        }
        prefs.edit().remove(KEY_TREE_URIS).apply()
    }

    fun describeAuthorizedTree(uri: Uri): String {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull().orEmpty()
        val cleaned = docId.substringAfter(':', docId).trim('/')
        return cleaned.ifEmpty { uri.lastPathSegment ?: "已授权目录" }
    }

    fun buildInitialTreeUriForTrack(track: Track?): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || track == null) return null
        val audioFolder = track.filePath?.let { File(it).parent } ?: track.folderPath
        if (audioFolder.isNullOrBlank()) return null
        val relPath = extractStorageRelativePath(audioFolder).trim('/')
        if (relPath.isEmpty()) return null
        return runCatching {
            DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents",
                "primary:$relPath"
            )
        }.getOrNull()
    }

    fun importLyricForTrack(trackId: String, sourceUri: Uri): String? {
        if (trackId.isBlank()) return null
        val displayName = queryDisplayName(sourceUri) ?: sourceUri.lastPathSegment ?: "lyric.lrc"
        val ext = displayName.substringAfterLast('.', "").lowercase(Locale.US)
            .takeIf { it in SUPPORTED_LYRIC_EXTENSIONS }
            ?: "lrc"

        val bytes = readUriCapped(sourceUri, MAX_LYRIC_BYTES) ?: return null
        if (bytes.isEmpty()) return null

        if (!importedDir.exists()) importedDir.mkdirs()
        clearImportedLyric(trackId)
        val outFile = File(importedDir, "${safeTrackKey(trackId)}.$ext")
        return runCatching {
            outFile.writeBytes(bytes)
            displayName
        }.onFailure {
            CairnLogger.w(TAG, "Failed to cache imported lyric for $trackId", it)
        }.getOrNull()
    }

    fun readImportedLyric(trackId: String): Pair<String, ByteArray>? {
        if (trackId.isBlank() || !importedDir.exists()) return null
        val prefix = "${safeTrackKey(trackId)}."
        val file = importedDir.listFiles()?.firstOrNull {
            it.isFile && it.name.startsWith(prefix) && it.length() in 1..MAX_LYRIC_BYTES
        } ?: return null
        val ext = file.extension.lowercase(Locale.US)
        return runCatching { ext to file.readBytes() }.getOrNull()
    }

    fun hasImportedLyric(trackId: String): Boolean {
        if (trackId.isBlank() || !importedDir.exists()) return false
        val prefix = "${safeTrackKey(trackId)}."
        return importedDir.listFiles()?.any { it.isFile && it.name.startsWith(prefix) && it.length() > 0 } == true
    }

    fun clearImportedLyric(trackId: String): Boolean {
        if (trackId.isBlank() || !importedDir.exists()) return false
        val prefix = "${safeTrackKey(trackId)}."
        var deleted = false
        importedDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.startsWith(prefix) && file.delete()) {
                deleted = true
            }
        }
        return deleted
    }

    /**
     * Searches authorized SAF document trees for sidecar lyric files matching [baseName]
     * (or common title/artist variants inside the granted folder).
     */
    fun findSidecarLyrics(
        track: Track,
        baseName: String,
        targetExtensions: Set<String>
    ): Map<String, ByteArray> {
        val trees = getAuthorizedTreeUris()
        if (trees.isEmpty()) return emptyMap()

        val candidateNames = buildCandidateBaseNames(track, baseName)
        val out = LinkedHashMap<String, ByteArray>()

        for (treeUri in trees) {
            val folderDocId = resolveMatchingFolderDocId(treeUri, track) ?: continue
            val children = listChildren(treeUri, folderDocId)
            if (children.isEmpty()) continue

            for (child in children) {
                if (child.isDirectory || child.size > MAX_LYRIC_BYTES) continue
                val matchedExt = matchCandidateExtension(child.name, candidateNames, targetExtensions) ?: continue
                if (out.containsKey(matchedExt)) continue
                val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, child.docId)
                val bytes = readUriCapped(docUri, MAX_LYRIC_BYTES) ?: continue
                if (bytes.isNotEmpty()) {
                    out[matchedExt] = bytes
                }
            }
            if (out.isNotEmpty()) break
        }
        return out
    }

    private data class SafChild(
        val docId: String,
        val name: String,
        val isDirectory: Boolean,
        val size: Long
    )

    private fun resolveMatchingFolderDocId(treeUri: Uri, track: Track): String? {
        val treeRootId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return null
        val audioFolder = track.filePath?.let { File(it).parent } ?: track.folderPath
        if (audioFolder.isNullOrBlank()) return treeRootId

        val treeRelPath = treeRootId.substringAfter(':', treeRootId).trim('/')
        val audioRelPath = extractStorageRelativePath(audioFolder)
        val audioSegments = audioRelPath.split('/').filter { it.isNotEmpty() }

        val remainingSegments: List<String>? = when {
            treeRelPath.isEmpty() -> audioSegments
            audioRelPath.equals(treeRelPath, ignoreCase = true) -> emptyList()
            audioRelPath.startsWith("$treeRelPath/", ignoreCase = true) -> {
                audioRelPath.substring(treeRelPath.length + 1).split('/').filter { it.isNotEmpty() }
            }
            else -> {
                val rootName = treeRelPath.substringAfterLast('/')
                val idx = audioSegments.indexOfLast { it.equals(rootName, ignoreCase = true) }
                if (idx >= 0) audioSegments.subList(idx + 1, audioSegments.size) else null
            }
        }

        if (remainingSegments != null) {
            var currentDocId = treeRootId
            var walked = true
            for (seg in remainingSegments) {
                val childDir = listChildren(treeUri, currentDocId)
                    .firstOrNull { it.isDirectory && it.name.equals(seg, ignoreCase = true) }
                if (childDir == null) {
                    walked = false
                    break
                }
                currentDocId = childDir.docId
            }
            if (walked) return currentDocId
        }
        return treeRootId
    }

    private fun extractStorageRelativePath(rawFolderPath: String): String {
        val normalized = rawFolderPath.replace('\\', '/').trim('/')
        if (normalized.startsWith("storage/emulated/")) {
            val parts = normalized.split('/')
            if (parts.size > 3) {
                return parts.drop(3).joinToString("/")
            }
            return ""
        }
        if (normalized.startsWith("storage/")) {
            val parts = normalized.split('/')
            if (parts.size > 2) {
                return parts.drop(2).joinToString("/")
            }
            return ""
        }
        return normalized
    }

    private fun listChildren(treeUri: Uri, parentDocId: String): List<SafChild> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE
        )
        val out = ArrayList<SafChild>()
        runCatching {
            appContext.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                while (cursor.moveToNext()) {
                    val docId = if (idCol >= 0) cursor.getString(idCol) else null
                    val name = if (nameCol >= 0) cursor.getString(nameCol) else null
                    if (docId.isNullOrBlank() || name.isNullOrBlank()) continue
                    val mime = if (mimeCol >= 0) cursor.getString(mimeCol) else null
                    val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 1L
                    out.add(
                        SafChild(
                            docId = docId,
                            name = name,
                            isDirectory = mime == DocumentsContract.Document.MIME_TYPE_DIR,
                            size = size
                        )
                    )
                }
            }
        }
        return out
    }

    private fun buildCandidateBaseNames(track: Track, baseName: String): List<String> {
        val candidates = LinkedHashSet<String>(4)
        if (baseName.isNotBlank()) candidates.add(baseName.lowercase(Locale.US))
        val title = track.title.trim()
        val artist = track.artist.trim()
        if (title.isNotEmpty() && title != "未知歌曲") {
            if (artist.isNotEmpty() && artist != "未知艺术家") {
                candidates.add("$title - $artist".lowercase(Locale.US))
                candidates.add("$artist - $title".lowercase(Locale.US))
            }
            candidates.add(title.lowercase(Locale.US))
        }
        return candidates.toList()
    }

    private fun matchCandidateExtension(
        fileName: String,
        candidateBaseNames: List<String>,
        targetExtensions: Set<String>
    ): String? {
        val lower = fileName.lowercase(Locale.US)
        for (base in candidateBaseNames) {
            for (ext in targetExtensions) {
                if (lower == "$base.$ext") return ext
            }
        }
        return null
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            appContext.contentResolver.query(
                uri,
                arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
    }

    private fun readUriCapped(uri: Uri, maxBytes: Int): ByteArray? {
        return runCatching {
            appContext.contentResolver.openInputStream(uri)?.use { input ->
                val buffer = ByteArray(8192)
                val out = java.io.ByteArrayOutputStream()
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    total += read
                    if (total > maxBytes) return null
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
        }.getOrNull()
    }

    private fun safeTrackKey(trackId: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(trackId.toByteArray(Charsets.UTF_8))
        return buildString(32) {
            for (i in 0 until minOf(16, digest.size)) {
                val b = digest[i].toInt() and 0xFF
                append(HEX_DIGITS[b ushr 4])
                append(HEX_DIGITS[b and 0x0F])
            }
        }
    }

    companion object {
        private const val TAG = "LocalLyricStorage"
        private const val HEX_DIGITS = "0123456789abcdef"
        private const val PREFS_NAME = "cairn_local_lyric_storage"
        private const val KEY_TREE_URIS = "authorized_tree_uris"
        private const val IMPORTED_DIR_NAME = "imported_lyrics"
        private const val MAX_LYRIC_BYTES = 512 * 1024
        private val SUPPORTED_LYRIC_EXTENSIONS = setOf(
            "yrc", "qrc", "krc", "elrc", "lrcx", "ttml", "lrc", "tlyric", "tlrc", "txt"
        )
    }
}
