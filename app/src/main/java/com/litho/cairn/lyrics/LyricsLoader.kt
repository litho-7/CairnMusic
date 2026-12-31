package com.litho.cairn.lyrics

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import com.litho.cairn.data.local.CairnOnlineMarker
import com.litho.cairn.data.local.CairnTrackMetadataTag
import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackSourceType
import com.litho.cairn.diagnostics.CairnLogger
import com.litho.cairn.flavor.OnlineSourceEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.Locale

/** Loads local lyrics (imported -> sidecar -> embedded -> paired online) or delegates plugin tracks. */
class LyricsLoader(
    private val onlineSourceEngine: OnlineSourceEngine,
    private val context: Context? = null,
    private val localLyricStorage: LocalLyricStorage? = null
) {

    suspend fun load(track: Track): ParsedLyrics = withContext(Dispatchers.IO) {
        when (track.sourceType) {
            TrackSourceType.LOCAL -> loadLocalLyrics(track)
            TrackSourceType.PLUGIN -> loadPluginLyrics(track)
        }
    }

    private suspend fun loadLocalLyrics(track: Track): ParsedLyrics {
        val audioFile = track.filePath?.takeIf { it.isNotBlank() }?.let(::File)
        val parent = audioFile?.parentFile
        val baseName = audioFile?.nameWithoutExtension
            ?: track.title.takeIf { it.isNotBlank() && it != "未知歌曲" }
            ?: ""

        val imported = localLyricStorage?.readImportedLyric(track.id)
        val sidecarMap = if (baseName.isNotEmpty()) {
            collectSidecars(track, parent, baseName)
        } else {
            LinkedHashMap()
        }

        val lrcRaw = sidecarMap["lrc"]?.let { readTextWithCharsetDetection(it) }
        val explicitTransRaw = findExplicitTransRaw(sidecarMap)
        var lazyBilingualTrans: String? = null
        var bilingualComputed = false
        fun resolveEffectiveTrans(): String? {
            if (explicitTransRaw != null) return explicitTransRaw
            if (!bilingualComputed) {
                bilingualComputed = true
                lazyBilingualTrans = LrcParser.extractBilingualTranslations(lrcRaw)
            }
            return lazyBilingualTrans
        }

        if (imported != null) {
            val (ext, bytes) = imported
            val decoded = decodeSidecarText(ext, bytes)
            val parsedImported = if (ext in VERBATIM_EXTENSION_SET) {
                LrcParser.parse(
                    rawLrc = lrcRaw,
                    rawTranslation = resolveEffectiveTrans(),
                    rawVerbatim = decoded
                )
            } else {
                LrcParser.parse(
                    rawLrc = decoded,
                    rawTranslation = explicitTransRaw
                )
            }
            if (!parsedImported.isEmpty) return parsedImported
        }

        for (ext in VERBATIM_EXTENSIONS) {
            val bytes = sidecarMap[ext] ?: continue
            val rawVerbatim = decodeSidecarText(ext, bytes)
            val parsed = LrcParser.parse(
                rawLrc = lrcRaw,
                rawTranslation = resolveEffectiveTrans(),
                rawVerbatim = rawVerbatim
            )
            if (!parsed.isEmpty) return parsed
        }

        if (!lrcRaw.isNullOrBlank() && LrcParser.looksLikeVerbatim(lrcRaw)) {
            val parsedLrcVerbatim = LrcParser.parse(
                rawLrc = lrcRaw,
                rawTranslation = explicitTransRaw
            )
            if (!parsedLrcVerbatim.isEmpty) return parsedLrcVerbatim
        }

        val embeddedResult = runCatching { readEmbeddedLyrics(audioFile, track.contentUri) }
            .onFailure { CairnLogger.d("LyricsLoader", "Embedded lyric read failed", it) }
            .getOrNull()
        val parsedEmbedded = if (embeddedResult != null && !embeddedResult.isEmpty) {
            LrcParser.parse(
                rawLrc = embeddedResult.lrc,
                rawTranslation = embeddedResult.translation ?: resolveEffectiveTrans(),
                rawVerbatim = embeddedResult.verbatim
            )
        } else {
            ParsedLyrics()
        }
        if (parsedEmbedded.isVerbatim) {
            return parsedEmbedded
        }

        if (!lrcRaw.isNullOrBlank()) {
            val parsedLrc = LrcParser.parse(
                rawLrc = lrcRaw,
                rawTranslation = explicitTransRaw
            )
            if (!parsedLrc.isEmpty) return parsedLrc
        }

        if (!parsedEmbedded.isEmpty) return parsedEmbedded

        // Paired online lyrics fallback (no-op in store flavor).
        val marker = CairnOnlineMarker.parseExtraJson(track.extraJson)
            ?: audioFile?.takeIf { it.isFile && it.canRead() }?.let {
                runCatching { CairnTrackMetadataTag.readCairnMarker(it) }.getOrNull()
            }
        if (marker != null && marker.platform.isNotEmpty() && marker.sourceId.isNotEmpty()) {
            val pairedTrack = Track(
                id = marker.trackId,
                sourceType = TrackSourceType.PLUGIN,
                pluginId = marker.platform,
                sourceTrackId = marker.sourceId,
                title = marker.title.ifEmpty { track.title },
                artist = marker.artist.ifEmpty { track.artist },
                album = marker.album.ifEmpty { track.album }
            )
            val online = loadPluginLyrics(pairedTrack)
            if (!online.isEmpty) return online
        }
        return ParsedLyrics()
    }

    private suspend fun loadPluginLyrics(track: Track): ParsedLyrics {
        val result = runCatching { onlineSourceEngine.getLyrics(track) }
            .onFailure { CairnLogger.w("LyricsLoader", "Online lyric fetch failed for ${track.id}", it) }
            .getOrNull()
        return LrcParser.parse(
            rawLrc = result?.lrc,
            rawTranslation = result?.tlyric,
            rawVerbatim = result?.verbatim
        )
    }

    private fun collectSidecars(
        track: Track,
        parent: File?,
        baseName: String
    ): LinkedHashMap<String, ByteArray> {
        val sidecarMap = LinkedHashMap<String, ByteArray>()
        collectDirectSidecars(parent, baseName, sidecarMap)
        val directKeys = sidecarMap.keys.joinToString(",")

        val hasVerbatimAfterDirect = VERBATIM_EXTENSIONS.any { sidecarMap.containsKey(it) }
        val hasTransAfterDirect = TRANSLATION_EXTENSIONS.any { sidecarMap.containsKey(it) }
        if ((!hasVerbatimAfterDirect || !hasTransAfterDirect) && context != null) {
            collectMediaStoreSidecars(parent?.absolutePath, baseName, sidecarMap)
        }

        val hasVerbatimNow = VERBATIM_EXTENSIONS.any { sidecarMap.containsKey(it) }
        val hasTransNow = TRANSLATION_EXTENSIONS.any { sidecarMap.containsKey(it) }
        if (localLyricStorage != null && (!hasVerbatimNow || !hasTransNow)) {
            val safSidecars = localLyricStorage.findSidecarLyrics(track, baseName, ALL_SIDECAR_EXTENSIONS)
            for ((ext, bytes) in safSidecars) {
                sidecarMap.putIfAbsent(ext, bytes)
            }
        }
        CairnLogger.d(
            "LyricsLoader",
            "Local sidecars track=${track.id} base=$baseName direct=[$directKeys] all=${sidecarMap.keys}"
        )
        return sidecarMap
    }

    private fun findExplicitTransRaw(sidecarMap: Map<String, ByteArray>): String? {
        for (ext in TRANSLATION_EXTENSIONS) {
            val bytes = sidecarMap[ext] ?: continue
            val text = readTextWithCharsetDetection(bytes)
            if (text.isNotBlank()) return text
        }
        return null
    }

    private fun collectDirectSidecars(
        parent: File?,
        baseName: String,
        out: MutableMap<String, ByteArray>
    ) {
        if (parent == null) return
        var missingCount = 0
        for (ext in ALL_SIDECAR_EXTENSIONS) {
            val sidecar = File(parent, "$baseName.$ext")
            if (sidecar.isFile && sidecar.canRead() && sidecar.length() in 1..MAX_LRC_BYTES) {
                runCatching { sidecar.readBytes() }.getOrNull()?.let { out[ext] = it }
            }
            if (!out.containsKey(ext)) {
                missingCount++
            }
        }
        if (missingCount == 0) return
        // Case-insensitive pass for filesystems where Song.YRC / Song.LRC differs in case.
        // Filter by filename in memory before issuing stat() syscalls (isFile/canRead/length).
        if (parent.isDirectory && parent.canRead()) {
            val lowerBase = baseName.lowercase(Locale.US)
            val missingNames = HashMap<String, String>(missingCount * 2)
            for (ext in ALL_SIDECAR_EXTENSIONS) {
                if (!out.containsKey(ext)) {
                    missingNames["$lowerBase.$ext"] = ext
                }
            }
            parent.listFiles()?.forEach { file ->
                val ext = missingNames[file.name.lowercase(Locale.US)] ?: return@forEach
                if (file.isFile && file.canRead() && file.length() in 1..MAX_LRC_BYTES) {
                    runCatching { file.readBytes() }.getOrNull()?.let { out[ext] = it }
                }
            }
        }
    }

    private fun collectMediaStoreSidecars(
        parentPath: String?,
        baseName: String,
        out: MutableMap<String, ByteArray>
    ) {
        val appContext = context ?: return
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Files.getContentUri("external")
        }
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            @Suppress("DEPRECATION")
            MediaStore.Files.FileColumns.DATA,
            MediaStore.Files.FileColumns.SIZE
        )
        val selection = "${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE ?"
        val args = arrayOf("$baseName.%")
        val lowerBase = baseName.lowercase(Locale.US)
        val normalizedParent = parentPath?.replace('\\', '/')?.trimEnd('/')

        runCatching {
            appContext.contentResolver.query(collection, projection, selection, args, null)?.use { cursor ->
                val idCol = cursor.getColumnIndex(MediaStore.Files.FileColumns._ID)
                val nameCol = cursor.getColumnIndex(MediaStore.Files.FileColumns.DISPLAY_NAME)
                @Suppress("DEPRECATION")
                val dataCol = cursor.getColumnIndex(MediaStore.Files.FileColumns.DATA)
                val sizeCol = cursor.getColumnIndex(MediaStore.Files.FileColumns.SIZE)
                while (cursor.moveToNext()) {
                    val name = if (nameCol >= 0) cursor.getString(nameCol) else null
                    if (name.isNullOrBlank()) continue
                    val lowerName = name.lowercase(Locale.US)
                    val matchedExt = ALL_SIDECAR_EXTENSIONS.firstOrNull { lowerName == "$lowerBase.$it" }
                        ?: continue
                    if (out.containsKey(matchedExt)) continue
                    val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 1L
                    if (size !in 1..MAX_LRC_BYTES) continue

                    val dataPath = if (dataCol >= 0) cursor.getString(dataCol) else null
                    if (normalizedParent != null && !dataPath.isNullOrBlank()) {
                        val entryParent = File(dataPath).parent?.replace('\\', '/')?.trimEnd('/')
                        if (entryParent != null && !entryParent.equals(normalizedParent, ignoreCase = true)) {
                            continue
                        }
                    }

                    val id = if (idCol >= 0) cursor.getLong(idCol) else -1L
                    if (id < 0L) continue
                    val uri = ContentUris.withAppendedId(collection, id)
                    readUriCapped(appContext, uri, MAX_LRC_BYTES)?.let { bytes ->
                        if (bytes.isNotEmpty()) out[matchedExt] = bytes
                    }
                }
            }
        }
    }

    private fun readEmbeddedLyrics(audioFile: File?, contentUri: String?): EmbeddedLyricsResult {
        if (audioFile != null && audioFile.isFile && audioFile.canRead()) {
            val direct = EmbeddedLyricsReader.read(audioFile)
            if (!direct.isEmpty) return direct
        }
        val appContext = context ?: return EmbeddedLyricsResult()
        if (contentUri.isNullOrBlank()) return EmbeddedLyricsResult()
        val parsedUri = runCatching { Uri.parse(contentUri) }.getOrNull() ?: return EmbeddedLyricsResult()
        appContext.contentResolver.openFileDescriptor(parsedUri, "r")?.use { pfd ->
            FileInputStream(pfd.fileDescriptor).use { fis ->
                return FileChannelSource(fis.channel, pfd).use { source ->
                    EmbeddedLyricsReader.read(source)
                }
            }
        }
        return EmbeddedLyricsResult()
    }

    private fun decodeSidecarText(ext: String, bytes: ByteArray): String {
        return if (ext == "krc") {
            LrcParser.decodeKrcBytes(bytes) ?: readTextWithCharsetDetection(bytes)
        } else {
            readTextWithCharsetDetection(bytes)
        }
    }

    private fun readUriCapped(context: Context, uri: Uri, maxBytes: Int): ByteArray? {
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val buf = ByteArray(8192)
                val out = ByteArrayOutputStream()
                var total = 0
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    total += read
                    if (total > maxBytes) return null
                    out.write(buf, 0, read)
                }
                out.toByteArray()
            }
        }.getOrNull()
    }

    private fun readTextWithCharsetDetection(bytes: ByteArray): String {
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8)
        }
        if (bytes.size >= 2 &&
            ((bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) ||
                (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()))
        ) {
            return String(bytes, StandardCharsets.UTF_16)
        }
        val utf8 = String(bytes, StandardCharsets.UTF_8)
        if (!utf8.contains('\uFFFD')) return utf8
        return runCatching { String(bytes, Charset.forName("GB18030")) }.getOrDefault(utf8)
    }

    companion object {
        private const val MAX_LRC_BYTES = 512 * 1024 // 512KB safety cap
        private val VERBATIM_EXTENSIONS = arrayOf("yrc", "qrc", "krc", "elrc", "lrcx", "ttml")
        private val VERBATIM_EXTENSION_SET = VERBATIM_EXTENSIONS.toSet()
        private val TRANSLATION_EXTENSIONS = arrayOf(
            "tlyric", "tlyric.lrc", "tlrc", "trans.lrc", "tr.lrc", "zh.lrc", "zh-cn.lrc"
        )
        private val ALL_SIDECAR_EXTENSIONS = linkedSetOf(
            "yrc", "qrc", "krc", "elrc", "lrcx", "ttml", "lrc",
            "tlyric", "tlyric.lrc", "tlrc", "trans.lrc", "tr.lrc", "zh.lrc", "zh-cn.lrc"
        )
    }
}
