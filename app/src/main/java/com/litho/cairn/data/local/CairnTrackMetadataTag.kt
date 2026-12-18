package com.litho.cairn.data.local

import android.media.AudioFormat
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.data.model.Track
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

data class CairnOnlineMarker(
    val platform: String,
    val sourceId: String,
    val trackId: String,
    val quality: String,
    val title: String = "",
    val artist: String = "",
    val album: String = ""
) {
    fun toCommentString(): String = "$MARKER_PREFIX${toCoreJson()}"

    fun toExtraJsonWrapper(): String = "{\"cairnOnline\":${toCoreJson()}}"

    private fun toCoreJson(): String {
        val parts = ArrayList<String>(8)
        parts.add("\"v\":1")
        parts.add("\"source\":\"online\"")
        parts.add("\"platform\":\"${escapeJson(platform)}\"")
        parts.add("\"sourceId\":\"${escapeJson(sourceId)}\"")
        parts.add("\"trackId\":\"${escapeJson(trackId)}\"")
        parts.add("\"quality\":\"${escapeJson(quality)}\"")
        if (title.isNotEmpty()) parts.add("\"title\":\"${escapeJson(title)}\"")
        if (artist.isNotEmpty()) parts.add("\"artist\":\"${escapeJson(artist)}\"")
        if (album.isNotEmpty()) parts.add("\"album\":\"${escapeJson(album)}\"")
        return "{${parts.joinToString(",")}}"
    }

    companion object {
        const val MARKER_PREFIX = "CAIRN_META:"

        fun fromTrack(track: Track, quality: String): CairnOnlineMarker {
            val platform = MusicPlatform.normalizeCode(track.platformCode, track.extraJson)
                ?: track.pluginId.orEmpty()
            return CairnOnlineMarker(
                platform = platform,
                sourceId = track.sourceTrackId,
                trackId = track.id,
                quality = quality,
                title = track.title,
                artist = track.artist,
                album = track.album
            )
        }

        fun parseComment(raw: String?): CairnOnlineMarker? {
            if (raw.isNullOrBlank()) return null
            val idx = raw.indexOf(MARKER_PREFIX)
            if (idx < 0) return null
            val jsonStr = raw.substring(idx + MARKER_PREFIX.length).trim()
            return parseCoreJson(jsonStr)
        }

        fun parseExtraJson(extraJson: String?): CairnOnlineMarker? {
            if (extraJson.isNullOrBlank() || !extraJson.contains("cairnOnline")) return null
            val keyIdx = extraJson.indexOf("\"cairnOnline\"")
            if (keyIdx < 0) return null
            val objStart = extraJson.indexOf('{', keyIdx)
            if (objStart < 0) return null
            val objEnd = extraJson.indexOf('}', objStart)
            if (objEnd <= objStart) return null
            return parseCoreJson(extraJson.substring(objStart, objEnd + 1))
        }

        private fun parseCoreJson(json: String): CairnOnlineMarker? {
            val trimmed = json.trimStart()
            if (!trimmed.startsWith("{")) return null
            var platform = ""
            var sourceId = ""
            var trackId = ""
            var quality: String? = null
            var title = ""
            var artist = ""
            var album = ""

            var i = 1
            val len = trimmed.length
            while (i < len) {
                while (i < len && (trimmed[i] == ' ' || trimmed[i] == '\t' || trimmed[i] == '\n' || trimmed[i] == '\r' || trimmed[i] == ',')) {
                    i++
                }
                if (i >= len || trimmed[i] == '}') break
                if (trimmed[i] != '"') {
                    i++
                    continue
                }
                val keyPair = readJsonString(trimmed, i + 1) ?: break
                val key = keyPair.first
                i = keyPair.second + 1
                while (i < len && (trimmed[i] == ' ' || trimmed[i] == '\t' || trimmed[i] == '\n' || trimmed[i] == '\r')) {
                    i++
                }
                if (i >= len || trimmed[i] != ':') break
                i++
                while (i < len && (trimmed[i] == ' ' || trimmed[i] == '\t' || trimmed[i] == '\n' || trimmed[i] == '\r')) {
                    i++
                }
                if (i >= len) break
                if (trimmed[i] == '"') {
                    val valPair = readJsonString(trimmed, i + 1) ?: break
                    val value = valPair.first
                    i = valPair.second + 1
                    when (key) {
                        "platform" -> platform = value.trim()
                        "sourceId" -> sourceId = value.trim()
                        "trackId" -> trackId = value.trim()
                        "quality" -> quality = value
                        "title" -> title = value
                        "artist" -> artist = value
                        "album" -> album = value
                    }
                } else {
                    i = skipJsonValue(trimmed, i)
                }
            }

            if (platform.isEmpty() && trackId.isEmpty()) return null
            return CairnOnlineMarker(
                platform = platform,
                sourceId = sourceId,
                trackId = trackId.ifEmpty { Track.pluginTrackId(platform, sourceId) },
                quality = quality ?: "standard",
                title = title,
                artist = artist,
                album = album
            )
        }

        private fun readJsonString(json: String, start: Int): Pair<String, Int>? {
            var i = start
            val len = json.length
            var hasEscape = false
            while (i < len) {
                val ch = json[i]
                if (ch == '"') {
                    val result = if (hasEscape) unescapeJson(json.substring(start, i)) else json.substring(start, i)
                    return result to i
                }
                if (ch == '\\') {
                    hasEscape = true
                    i += 2
                } else {
                    i++
                }
            }
            return null
        }

        private fun skipJsonValue(json: String, start: Int): Int {
            var i = start
            val len = json.length
            var depth = 0
            var inString = false
            while (i < len) {
                val ch = json[i]
                if (inString) {
                    if (ch == '\\') {
                        i += 2
                        continue
                    }
                    if (ch == '"') inString = false
                } else {
                    when (ch) {
                        '"' -> inString = true
                        '{', '[' -> depth++
                        '}', ']' -> {
                            if (depth == 0) return i
                            depth--
                        }
                        ',' -> if (depth == 0) return i
                    }
                }
                i++
            }
            return len
        }

        private fun escapeJson(value: String): String = buildString(value.length) {
            for (ch in value) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
        }

        private fun unescapeJson(value: String): String = buildString(value.length) {
            var i = 0
            while (i < value.length) {
                val ch = value[i]
                if (ch == '\\' && i + 1 < value.length) {
                    when (val next = value[i + 1]) {
                        '\\' -> append('\\')
                        '"' -> append('"')
                        'n' -> append('\n')
                        'r' -> append('\r')
                        't' -> append('\t')
                        else -> append(next)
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

data class AudioTechnicalInfo(
    val fileSizeBytes: Long = 0L,
    val sampleRateHz: Int = 0,
    val channelCount: Int = 0,
    val bitrateKbps: Int = 0,
    val bitDepth: Int = 0,
    val mimeType: String? = null,
    val marker: CairnOnlineMarker? = null
)

/**
 * Reads and embeds structured Cairn source pairing tags (`CAIRN_META:...`) inside
 * MP3 (ID3v2 COMM) and FLAC (Vorbis COMMENT) metadata blocks without loading full audio files.
 */
object CairnTrackMetadataTag {

    private const val MAX_HEADER_BYTES = 2 * 1024 * 1024
    private const val COMM_DESC = "CairnSource"

    fun readTechnicalInfo(file: File): AudioTechnicalInfo {
        if (!file.isFile || !file.canRead()) return AudioTechnicalInfo()
        val size = file.length()
        val marker = runCatching { readCairnMarker(file) }.getOrNull()
        var sampleRate = 0
        var channels = 0
        var bitrate = 0
        var bitDepth = 0
        var mime: String? = null
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val trackMime = format.getString(MediaFormat.KEY_MIME)
                if (trackMime?.startsWith("audio/") == true) {
                    mime = trackMime
                    if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    }
                    if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                    if (format.containsKey(MediaFormat.KEY_BIT_RATE)) {
                        bitrate = (format.getInteger(MediaFormat.KEY_BIT_RATE) / 1000).coerceAtLeast(0)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                        format.containsKey(MediaFormat.KEY_PCM_ENCODING)
                    ) {
                        bitDepth = pcmEncodingToBits(format.getInteger(MediaFormat.KEY_PCM_ENCODING))
                    }
                    break
                }
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { extractor.release() }
        }
        if (bitDepth == 0 && (mime?.contains("flac", ignoreCase = true) == true || file.extension.equals("flac", ignoreCase = true))) {
            bitDepth = readFlacBitDepth(file)
        }
        return AudioTechnicalInfo(
            fileSizeBytes = size,
            sampleRateHz = sampleRate,
            channelCount = channels,
            bitrateKbps = bitrate,
            bitDepth = bitDepth,
            mimeType = mime,
            marker = marker
        )
    }

    private fun pcmEncodingToBits(encoding: Int): Int = when (encoding) {
        AudioFormat.ENCODING_PCM_8BIT -> 8
        AudioFormat.ENCODING_PCM_16BIT -> 16
        AudioFormat.ENCODING_PCM_FLOAT -> 32
        21 -> 24 // AudioFormat.ENCODING_PCM_24BIT_PACKED (API 31)
        22 -> 32 // AudioFormat.ENCODING_PCM_32BIT (API 31)
        else -> 0
    }

    private fun readFlacBitDepth(file: File): Int {
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                if (raf.length() < 26) return@runCatching 0
                val header = ByteArray(26)
                raf.readFully(header)
                if (header[0] != 'f'.code.toByte() ||
                    header[1] != 'L'.code.toByte() ||
                    header[2] != 'a'.code.toByte() ||
                    header[3] != 'C'.code.toByte()
                ) {
                    return@runCatching 0
                }
                val blockType = header[4].toInt() and 0x7F
                if (blockType != 0) return@runCatching 0
                // STREAMINFO starts at offset 8; bytes 18..21 pack sampleRate(20b), ch-1(3b), bps-1(5b), samples(4b)
                val b12 = header[20].toInt() and 0xFF
                val b13 = header[21].toInt() and 0xFF
                val bpsMinus1 = ((b12 and 0x01) shl 4) or ((b13 ushr 4) and 0x0F)
                (bpsMinus1 + 1).coerceIn(4, 32)
            }
        }.getOrDefault(0)
    }

    fun readCairnMarker(file: File): CairnOnlineMarker? {
        if (!file.isFile || !file.canRead() || file.length() < 16) return null
        RandomAccessFile(file, "r").use { raf ->
            val magic = ByteArray(4)
            raf.readFully(magic)
            val magicStr = String(magic, StandardCharsets.US_ASCII)
            return when {
                magicStr.startsWith("ID3") -> readId3CommentMarker(raf)
                magicStr == "fLaC" -> readFlacCommentMarker(raf)
                else -> null
            }
        }
    }

    fun writeCairnMarker(file: File, marker: CairnOnlineMarker, track: Track): Boolean {
        if (!file.isFile || !file.canRead() || !file.canWrite() || file.length() < 16) return false
        val comment = marker.toCommentString()
        return runCatching {
            val magic = ByteArray(4)
            RandomAccessFile(file, "r").use { it.readFully(magic) }
            val magicStr = String(magic, StandardCharsets.US_ASCII)
            when {
                magicStr == "fLaC" -> writeFlacCommentTag(file, comment, track)
                magicStr.startsWith("ID3") || looksLikeMp3Audio(file, magic) ->
                    writeId3CommentTag(file, comment, track)
                else -> false
            }
        }.getOrDefault(false)
    }

    private fun looksLikeMp3Audio(file: File, magic: ByteArray): Boolean {
        val ext = file.extension.lowercase()
        if (ext == "mp3") return true
        val b0 = magic[0].toInt() and 0xFF
        val b1 = magic[1].toInt() and 0xFF
        return b0 == 0xFF && (b1 and 0xE0) == 0xE0
    }

    private fun readId3CommentMarker(raf: RandomAccessFile): CairnOnlineMarker? {
        val header10 = ByteArray(10)
        raf.seek(0)
        if (raf.length() < 10) return null
        raf.readFully(header10)
        val versionMajor = header10[3].toInt() and 0xFF
        val flags = header10[5].toInt() and 0xFF
        val tagSize = syncSafeIntFromBytes(header10, 6)
        if (tagSize <= 0 || tagSize > MAX_HEADER_BYTES) return null

        if ((flags and 0x40) != 0) {
            val extBuf = ByteArray(4)
            raf.readFully(extBuf)
            val extSize = if (versionMajor >= 4) syncSafeIntFromBytes(extBuf, 0) else bigEndianIntFromBytes(extBuf, 0)
            if (extSize > 4) raf.seek(raf.filePointer + extSize - 4)
        }

        val endPos = (10L + tagSize).coerceAtMost(raf.length())
        while (raf.filePointer + 10 <= endPos) {
            raf.readFully(header10)
            if (header10[0].toInt() == 0) break
            val isComm = header10[0] == 'C'.code.toByte() &&
                header10[1] == 'O'.code.toByte() &&
                header10[2] == 'M'.code.toByte() &&
                header10[3] == 'M'.code.toByte()
            val frameSize = if (versionMajor >= 4) {
                syncSafeIntFromBytes(header10, 4)
            } else {
                bigEndianIntFromBytes(header10, 4)
            }
            if (frameSize <= 0 || raf.filePointer + frameSize > endPos) break

            if (isComm && frameSize > 4 && frameSize <= 65536) {
                val payload = ByteArray(frameSize)
                raf.readFully(payload)
                val decoded = decodeId3CommentPayload(payload)
                CairnOnlineMarker.parseComment(decoded)?.let { return it }
            } else {
                raf.seek(raf.filePointer + frameSize)
            }
        }
        return null
    }

    private fun decodeId3CommentPayload(payload: ByteArray): String? {
        if (payload.size <= 4) return null
        val encoding = payload[0].toInt() and 0xFF
        var offset = 4 // encoding(1) + lang(3)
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
        return String(payload, offset, payload.size - offset, charset)
    }

    private fun readFlacCommentMarker(raf: RandomAccessFile): CairnOnlineMarker? {
        raf.seek(4)
        val blockHeader = ByteArray(4)
        val fileLength = raf.length()
        while (raf.filePointer + 4 <= fileLength) {
            raf.readFully(blockHeader)
            val header = blockHeader[0].toInt() and 0xFF
            val isLast = (header and 0x80) != 0
            val blockType = header and 0x7F
            val length = ((blockHeader[1].toInt() and 0xFF) shl 16) or
                ((blockHeader[2].toInt() and 0xFF) shl 8) or
                (blockHeader[3].toInt() and 0xFF)
            if (length < 0 || raf.filePointer + length > fileLength) break

            if (blockType == 4 && length in 8..MAX_HEADER_BYTES) {
                val data = ByteArray(length)
                raf.readFully(data)
                parseVorbisCommentMarker(data)?.let { return it }
            } else {
                raf.seek(raf.filePointer + length)
            }
            if (isLast) break
        }
        return null
    }

    private fun parseVorbisCommentMarker(data: ByteArray): CairnOnlineMarker? {
        var pos = 0
        fun readLeInt(): Int {
            if (pos + 4 > data.size) return -1
            val v = (data[pos].toInt() and 0xFF) or
                ((data[pos + 1].toInt() and 0xFF) shl 8) or
                ((data[pos + 2].toInt() and 0xFF) shl 16) or
                ((data[pos + 3].toInt() and 0xFF) shl 24)
            pos += 4
            return v
        }
        val vendorLen = readLeInt()
        if (vendorLen < 0 || pos + vendorLen > data.size) return null
        pos += vendorLen
        val count = readLeInt()
        if (count <= 0) return null
        for (i in 0 until count) {
            val len = readLeInt()
            if (len < 0 || pos + len > data.size) break
            val entry = String(data, pos, len, StandardCharsets.UTF_8)
            pos += len
            val eq = entry.indexOf('=')
            if (eq > 0) {
                val key = entry.substring(0, eq).uppercase()
                if (key == "COMMENT" || key == "DESCRIPTION" || key == "CAIRN_SOURCE") {
                    CairnOnlineMarker.parseComment(entry.substring(eq + 1))?.let { return it }
                }
            }
        }
        return null
    }

    private fun writeId3CommentTag(file: File, comment: String, track: Track): Boolean {
        val bytes = ByteArray(4)
        RandomAccessFile(file, "r").use { it.readFully(bytes) }
        val hasId3 = String(bytes, 0, 3, StandardCharsets.US_ASCII) == "ID3"

        var audioStartOffset = 0L
        val existingFrames = ArrayList<Pair<String, ByteArray>>()
        var versionMajor = 3
        var hasTitle = false
        var hasArtist = false
        var hasAlbum = false

        if (hasId3) {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(3)
                versionMajor = raf.readUnsignedByte().coerceIn(3, 4)
                raf.readUnsignedByte()
                val flags = raf.readUnsignedByte()
                val tagSize = readSyncSafeInt(raf)
                if (tagSize in 1..MAX_HEADER_BYTES && 10L + tagSize <= raf.length()) {
                    audioStartOffset = 10L + tagSize
                    if ((flags and 0x40) != 0) {
                        val extSize = if (versionMajor >= 4) readSyncSafeInt(raf) else raf.readInt()
                        if (extSize > 0) raf.skipBytes(extSize - 4)
                    }
                    while (raf.filePointer + 10 <= audioStartOffset) {
                        val idBytes = ByteArray(4)
                        raf.readFully(idBytes)
                        if (idBytes[0].toInt() == 0) break
                        val frameId = String(idBytes, StandardCharsets.US_ASCII)
                        val frameSize = if (versionMajor >= 4) readSyncSafeInt(raf) else raf.readInt()
                        val frameFlags = ByteArray(2)
                        raf.readFully(frameFlags)
                        if (frameSize <= 0 || raf.filePointer + frameSize > audioStartOffset) break
                        val payload = ByteArray(frameSize)
                        raf.readFully(payload)
                        val isCairnComm = frameId == "COMM" &&
                            decodeId3CommentPayload(payload)?.contains(CairnOnlineMarker.MARKER_PREFIX) == true
                        if (!isCairnComm) {
                            existingFrames.add(frameId to payload)
                            if (frameId == "TIT2") hasTitle = true
                            if (frameId == "TPE1") hasArtist = true
                            if (frameId == "TALB") hasAlbum = true
                        }
                    }
                }
            }
        }

        if (!hasTitle && track.title.isNotBlank()) {
            existingFrames.add("TIT2" to encodeId3TextPayload(track.title))
        }
        if (!hasArtist && track.artist.isNotBlank()) {
            existingFrames.add("TPE1" to encodeId3TextPayload(track.artist))
        }
        if (!hasAlbum && track.album.isNotBlank()) {
            existingFrames.add("TALB" to encodeId3TextPayload(track.album))
        }
        existingFrames.add("COMM" to encodeId3CommPayload(COMM_DESC, comment))

        val framesOut = ByteArrayOutputStream()
        for ((frameId, payload) in existingFrames) {
            framesOut.write(frameId.toByteArray(StandardCharsets.US_ASCII), 0, 4)
            framesOut.write(intToBigEndian(payload.size))
            framesOut.write(0)
            framesOut.write(0)
            framesOut.write(payload)
        }
        val framesBytes = framesOut.toByteArray()
        val tmp = File(file.parentFile, "${file.name}.cairntmp")
        FileOutputStream(tmp).use { fos ->
            fos.write("ID3".toByteArray(StandardCharsets.US_ASCII))
            fos.write(3) // ID3v2.3
            fos.write(0)
            fos.write(0)
            fos.write(encodeSyncSafeInt(framesBytes.size))
            fos.write(framesBytes)

            RandomAccessFile(file, "r").use { raf ->
                raf.seek(audioStartOffset)
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = raf.read(buf)
                    if (read <= 0) break
                    fos.write(buf, 0, read)
                }
            }
        }
        return replaceFile(tmp, file)
    }

    private fun writeFlacCommentTag(file: File, comment: String, track: Track): Boolean {
        val blocks = ArrayList<Pair<Int, ByteArray>>()
        var audioOffset = 4L
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(4)
            while (raf.filePointer + 4 <= raf.length()) {
                val header = raf.readUnsignedByte()
                val isLast = (header and 0x80) != 0
                val blockType = header and 0x7F
                val length = (raf.readUnsignedByte() shl 16) or
                    (raf.readUnsignedByte() shl 8) or
                    raf.readUnsignedByte()
                if (length < 0 || length > MAX_HEADER_BYTES * 4 || raf.filePointer + length > raf.length()) {
                    return false
                }
                val data = ByteArray(length)
                raf.readFully(data)
                blocks.add(blockType to data)
                audioOffset = raf.filePointer
                if (isLast) break
            }
        }
        if (blocks.isEmpty()) return false

        var vendor = "CairnMusic"
        val existingComments = ArrayList<String>()
        val filteredBlocks = ArrayList<Pair<Int, ByteArray>>()
        for ((type, data) in blocks) {
            if (type == 4) {
                parseExistingVorbisComments(data, existingComments)?.let { vendor = it }
            } else if (type != 1) { // drop padding to keep tidy
                filteredBlocks.add(type to data)
            }
        }

        val cleanedComments = existingComments.filterNot {
            it.uppercase().startsWith("COMMENT=${CairnOnlineMarker.MARKER_PREFIX}") ||
                it.uppercase().startsWith("CAIRN_SOURCE=")
        }.toMutableList()

        val hasTitle = cleanedComments.any { it.uppercase().startsWith("TITLE=") }
        val hasArtist = cleanedComments.any { it.uppercase().startsWith("ARTIST=") }
        val hasAlbum = cleanedComments.any { it.uppercase().startsWith("ALBUM=") }
        if (!hasTitle && track.title.isNotBlank()) cleanedComments.add("TITLE=${track.title}")
        if (!hasArtist && track.artist.isNotBlank()) cleanedComments.add("ARTIST=${track.artist}")
        if (!hasAlbum && track.album.isNotBlank()) cleanedComments.add("ALBUM=${track.album}")
        cleanedComments.add("COMMENT=$comment")

        val vorbisBytes = buildVorbisCommentBlock(vendor, cleanedComments)
        filteredBlocks.add(4 to vorbisBytes)

        val tmp = File(file.parentFile, "${file.name}.cairntmp")
        FileOutputStream(tmp).use { fos ->
            fos.write("fLaC".toByteArray(StandardCharsets.US_ASCII))
            for (i in filteredBlocks.indices) {
                val (type, data) = filteredBlocks[i]
                val isLastBit = if (i == filteredBlocks.lastIndex) 0x80 else 0x00
                fos.write(isLastBit or (type and 0x7F))
                fos.write((data.size ushr 16) and 0xFF)
                fos.write((data.size ushr 8) and 0xFF)
                fos.write(data.size and 0xFF)
                fos.write(data)
            }
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(audioOffset)
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = raf.read(buf)
                    if (read <= 0) break
                    fos.write(buf, 0, read)
                }
            }
        }
        return replaceFile(tmp, file)
    }

    private fun parseExistingVorbisComments(data: ByteArray, outComments: MutableList<String>): String? {
        var pos = 0
        fun readLeInt(): Int {
            if (pos + 4 > data.size) return -1
            val v = (data[pos].toInt() and 0xFF) or
                ((data[pos + 1].toInt() and 0xFF) shl 8) or
                ((data[pos + 2].toInt() and 0xFF) shl 16) or
                ((data[pos + 3].toInt() and 0xFF) shl 24)
            pos += 4
            return v
        }
        val vendorLen = readLeInt()
        if (vendorLen < 0 || pos + vendorLen > data.size) return null
        val vendor = String(data, pos, vendorLen, StandardCharsets.UTF_8)
        pos += vendorLen
        val count = readLeInt()
        if (count < 0) return vendor
        for (i in 0 until count) {
            val len = readLeInt()
            if (len < 0 || pos + len > data.size) break
            outComments.add(String(data, pos, len, StandardCharsets.UTF_8))
            pos += len
        }
        return vendor
    }

    private fun buildVorbisCommentBlock(vendor: String, comments: List<String>): ByteArray {
        val out = ByteArrayOutputStream()
        val vendorBytes = vendor.toByteArray(StandardCharsets.UTF_8)
        out.write(intToLittleEndian(vendorBytes.size))
        out.write(vendorBytes)
        out.write(intToLittleEndian(comments.size))
        for (c in comments) {
            val cb = c.toByteArray(StandardCharsets.UTF_8)
            out.write(intToLittleEndian(cb.size))
            out.write(cb)
        }
        return out.toByteArray()
    }

    private fun encodeId3TextPayload(text: String): ByteArray {
        val utf16 = text.toByteArray(StandardCharsets.UTF_16LE)
        return ByteArrayOutputStream(utf16.size + 3).apply {
            write(1) // UTF-16 with BOM
            write(0xFF)
            write(0xFE)
            write(utf16)
        }.toByteArray()
    }

    private fun encodeId3CommPayload(desc: String, text: String): ByteArray {
        val descUtf16 = desc.toByteArray(StandardCharsets.UTF_16LE)
        val textUtf16 = text.toByteArray(StandardCharsets.UTF_16LE)
        return ByteArrayOutputStream(6 + descUtf16.size + textUtf16.size + 4).apply {
            write(1) // UTF-16 with BOM
            write('e'.code)
            write('n'.code)
            write('g'.code)
            write(0xFF)
            write(0xFE)
            write(descUtf16)
            write(0)
            write(0)
            write(0xFF)
            write(0xFE)
            write(textUtf16)
        }.toByteArray()
    }

    private fun syncSafeIntFromBytes(b: ByteArray, offset: Int): Int =
        ((b[offset].toInt() and 0x7F) shl 21) or
            ((b[offset + 1].toInt() and 0x7F) shl 14) or
            ((b[offset + 2].toInt() and 0x7F) shl 7) or
            (b[offset + 3].toInt() and 0x7F)

    private fun bigEndianIntFromBytes(b: ByteArray, offset: Int): Int =
        ((b[offset].toInt() and 0xFF) shl 24) or
            ((b[offset + 1].toInt() and 0xFF) shl 16) or
            ((b[offset + 2].toInt() and 0xFF) shl 8) or
            (b[offset + 3].toInt() and 0xFF)

    private fun readSyncSafeInt(raf: RandomAccessFile): Int {
        val b0 = raf.readUnsignedByte()
        val b1 = raf.readUnsignedByte()
        val b2 = raf.readUnsignedByte()
        val b3 = raf.readUnsignedByte()
        return ((b0 and 0x7F) shl 21) or ((b1 and 0x7F) shl 14) or ((b2 and 0x7F) shl 7) or (b3 and 0x7F)
    }

    private fun encodeSyncSafeInt(value: Int): ByteArray = byteArrayOf(
        ((value ushr 21) and 0x7F).toByte(),
        ((value ushr 14) and 0x7F).toByte(),
        ((value ushr 7) and 0x7F).toByte(),
        (value and 0x7F).toByte()
    )

    private fun intToBigEndian(value: Int): ByteArray = byteArrayOf(
        ((value ushr 24) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte()
    )

    private fun intToLittleEndian(value: Int): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 24) and 0xFF).toByte()
    )

    private fun replaceFile(tmp: File, target: File): Boolean {
        if (!tmp.exists()) return false
        if (target.delete() && tmp.renameTo(target)) return true
        // Fallback copy if rename fails
        return runCatching {
            tmp.inputStream().use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            tmp.delete()
            true
        }.getOrElse {
            tmp.delete()
            false
        }
    }
}
