package com.litho.cairn.lyrics

import com.litho.cairn.data.local.CairnOnlineMarker
import com.litho.cairn.data.local.CairnTrackMetadataTag
import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackSourceType
import com.litho.cairn.flavor.OnlineSourceEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

/**
 * Loads synchronized lyrics with low memory footprint:
 * - Local tracks: external `.lrc` sidecar file first, then embedded ID3v2 USLT / FLAC Vorbis comment tags.
 * - Plugin tracks: delegates to [OnlineSourceEngine.getLyrics].
 */
class LyricsLoader(
    private val onlineSourceEngine: OnlineSourceEngine
) {

    suspend fun load(track: Track): ParsedLyrics = withContext(Dispatchers.IO) {
        when (track.sourceType) {
            TrackSourceType.LOCAL -> loadLocalLyrics(track)
            TrackSourceType.PLUGIN -> loadPluginLyrics(track)
        }
    }

    private suspend fun loadLocalLyrics(track: Track): ParsedLyrics {
        val filePath = track.filePath ?: return ParsedLyrics()
        val audioFile = File(filePath)
        if (!audioFile.exists()) return ParsedLyrics()

        val parent = audioFile.parentFile
        val baseName = audioFile.nameWithoutExtension

        val lrcRaw = File(parent, "$baseName.lrc")
            .takeIf { it.isFile && it.canRead() && it.length() in 1..MAX_LRC_BYTES }
            ?.let { readTextWithCharsetDetection(it.readBytes()) }

        // 1. Check verbatim sidecar files (.yrc / .qrc / .krc)
        for (ext in VERBATIM_EXTENSIONS) {
            val sidecar = File(parent, "$baseName.$ext")
            if (sidecar.isFile && sidecar.canRead() && sidecar.length() in 1..MAX_LRC_BYTES) {
                val bytes = sidecar.readBytes()
                val rawVerbatim = if (ext == "krc") {
                    LrcParser.decodeKrcBytes(bytes) ?: readTextWithCharsetDetection(bytes)
                } else {
                    readTextWithCharsetDetection(bytes)
                }
                val parsed = LrcParser.parse(rawLrc = lrcRaw, rawVerbatim = rawVerbatim)
                if (!parsed.isEmpty) return parsed
            }
        }

        // 2. External sidecar .lrc file (e.g. Song.flac -> Song.lrc, including enhanced <mm:ss.xx>)
        if (!lrcRaw.isNullOrBlank()) {
            val parsed = LrcParser.parse(lrcRaw)
            if (!parsed.isEmpty) return parsed
        }

        // 3. Embedded lyrics (ID3v2 USLT or FLAC Vorbis LYRICS)
        val embedded = runCatching { readEmbeddedLyrics(audioFile) }.getOrNull()
        val parsedEmbedded = LrcParser.parse(embedded)
        if (!parsedEmbedded.isEmpty) return parsedEmbedded

        // 4. If downloaded from Cairn online source, check paired online lyrics (no-op in store flavor)
        val marker = CairnOnlineMarker.parseExtraJson(track.extraJson)
            ?: runCatching { CairnTrackMetadataTag.readCairnMarker(audioFile) }.getOrNull()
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
        val result = runCatching { onlineSourceEngine.getLyrics(track) }.getOrNull()
        return LrcParser.parse(
            rawLrc = result?.lrc,
            rawTranslation = result?.tlyric,
            rawVerbatim = result?.verbatim
        )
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

    /**
     * Lightweight reader for embedded ID3v2 USLT (MP3) and FLAC Vorbis Comments (LYRICS/UNSYNCEDLYRICS).
     * Reads only metadata headers without loading the full audio file into memory.
     */
    private fun readEmbeddedLyrics(file: File): String? {
        RandomAccessFile(file, "r").use { raf ->
            if (raf.length() < 16) return null
            val magic = ByteArray(4)
            raf.readFully(magic)
            val magicStr = String(magic, StandardCharsets.US_ASCII)
            return when {
                magicStr.startsWith("ID3") -> readId3v2Uslt(raf)
                magicStr == "fLaC" -> readFlacVorbisLyrics(raf)
                else -> null
            }
        }
    }

    private fun readId3v2Uslt(raf: RandomAccessFile): String? {
        raf.seek(3)
        val versionMajor = raf.readUnsignedByte()
        raf.readUnsignedByte() // revision
        val flags = raf.readUnsignedByte()
        val tagSize = readSyncSafeInt(raf)
        if (tagSize <= 0 || tagSize > MAX_TAG_HEADER_BYTES) return null

        // Skip extended header if present
        if ((flags and 0x40) != 0) {
            val extSize = if (versionMajor >= 4) readSyncSafeInt(raf) else raf.readInt()
            if (extSize > 0) raf.skipBytes(extSize - 4)
        }

        val endPos = 10L + tagSize
        while (raf.filePointer + 10 <= endPos && raf.filePointer + 10 <= raf.length()) {
            val frameIdBytes = ByteArray(4)
            raf.readFully(frameIdBytes)
            if (frameIdBytes[0].toInt() == 0) break // padding
            val frameId = String(frameIdBytes, StandardCharsets.US_ASCII)
            val frameSize = if (versionMajor >= 4) readSyncSafeInt(raf) else raf.readInt()
            raf.skipBytes(2) // frame flags

            if (frameSize <= 0 || raf.filePointer + frameSize > endPos) break

            if (frameId == "USLT" && frameSize > 4 && frameSize <= MAX_LRC_BYTES) {
                val payload = ByteArray(frameSize)
                raf.readFully(payload)
                return decodeUsltPayload(payload)
            } else {
                raf.seek(raf.filePointer + frameSize)
            }
        }
        return null
    }

    private fun decodeUsltPayload(payload: ByteArray): String? {
        val encoding = payload[0].toInt() and 0xFF
        // Skip encoding(1) + language(3) = 4 bytes, then skip null-terminated content descriptor
        var offset = 4
        if (offset >= payload.size) return null

        val charset: Charset = when (encoding) {
            0 -> StandardCharsets.ISO_8859_1
            1 -> StandardCharsets.UTF_16
            2 -> StandardCharsets.UTF_16BE
            3 -> StandardCharsets.UTF_8
            else -> StandardCharsets.UTF_8
        }

        if (encoding == 1 || encoding == 2) {
            while (offset + 1 < payload.size) {
                if (payload[offset].toInt() == 0 && payload[offset + 1].toInt() == 0) {
                    offset += 2
                    break
                }
                offset += 2
            }
        } else {
            while (offset < payload.size) {
                if (payload[offset].toInt() == 0) {
                    offset += 1
                    break
                }
                offset += 1
            }
        }

        if (offset >= payload.size) return null
        return String(payload, offset, payload.size - offset, charset).trim().takeIf { it.isNotEmpty() }
    }

    private fun readFlacVorbisLyrics(raf: RandomAccessFile): String? {
        raf.seek(4)
        while (raf.filePointer + 4 <= raf.length()) {
            val header = raf.readUnsignedByte()
            val isLast = (header and 0x80) != 0
            val blockType = header and 0x7F
            val length = (raf.readUnsignedByte() shl 16) or
                (raf.readUnsignedByte() shl 8) or
                raf.readUnsignedByte()

            if (blockType == 4 && length in 8..MAX_TAG_HEADER_BYTES) {
                val data = ByteArray(length)
                raf.readFully(data)
                return parseVorbisCommentLyrics(data)
            } else {
                raf.seek(raf.filePointer + length)
            }
            if (isLast) break
        }
        return null
    }

    private fun parseVorbisCommentLyrics(data: ByteArray): String? {
        var pos = 0
        fun readLittleEndianInt(): Int {
            if (pos + 4 > data.size) return -1
            val v = (data[pos].toInt() and 0xFF) or
                ((data[pos + 1].toInt() and 0xFF) shl 8) or
                ((data[pos + 2].toInt() and 0xFF) shl 16) or
                ((data[pos + 3].toInt() and 0xFF) shl 24)
            pos += 4
            return v
        }

        val vendorLen = readLittleEndianInt()
        if (vendorLen < 0 || pos + vendorLen > data.size) return null
        pos += vendorLen

        val commentCount = readLittleEndianInt()
        if (commentCount <= 0) return null

        for (i in 0 until commentCount) {
            val len = readLittleEndianInt()
            if (len < 0 || pos + len > data.size) break
            val comment = String(data, pos, len, StandardCharsets.UTF_8)
            pos += len
            val eqIndex = comment.indexOf('=')
            if (eqIndex > 0) {
                val key = comment.substring(0, eqIndex).uppercase()
                if (key == "LYRICS" || key == "UNSYNCEDLYRICS" || key == "UNSYNCED LYRICS") {
                    return comment.substring(eqIndex + 1).trim().takeIf { it.isNotEmpty() }
                }
            }
        }
        return null
    }

    private fun readSyncSafeInt(raf: RandomAccessFile): Int {
        val b0 = raf.readUnsignedByte()
        val b1 = raf.readUnsignedByte()
        val b2 = raf.readUnsignedByte()
        val b3 = raf.readUnsignedByte()
        return ((b0 and 0x7F) shl 21) or ((b1 and 0x7F) shl 14) or ((b2 and 0x7F) shl 7) or (b3 and 0x7F)
    }

    companion object {
        private const val MAX_LRC_BYTES = 512 * 1024 // 512KB safety cap
        private const val MAX_TAG_HEADER_BYTES = 2 * 1024 * 1024 // 2MB safety cap
        private val VERBATIM_EXTENSIONS = arrayOf("yrc", "qrc", "krc")
    }
}
