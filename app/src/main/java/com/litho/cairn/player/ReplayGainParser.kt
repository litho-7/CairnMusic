package com.litho.cairn.player

import android.content.Context
import android.net.Uri
import com.litho.cairn.data.model.Track
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.util.Locale
import kotlin.math.min
import kotlin.math.pow

data class ReplayGainInfo(
    val trackGainDb: Float,
    val trackPeak: Float? = null,
    val referenceLufs: Float = DEFAULT_REFERENCE_LUFS,
    val isMeasuredCache: Boolean = false
) {
    /**
     * Computes exact linear playback gain for [targetLufs], clamping safely with [trackPeak]
     * headroom when peak metadata is available so peaks never clip full scale.
     */
    fun computeLinearGain(targetLufs: Float): Float {
        val shiftedDb = (trackGainDb + (targetLufs - referenceLufs)).coerceIn(MIN_SHIFTED_DB, MAX_SHIFTED_DB)
        val rawLinear = 10.0.pow(shiftedDb / 20.0).toFloat()
        val peak = trackPeak?.takeIf { it > 0.01f } ?: return rawLinear
        val maxPeakSafe = 0.99f / peak
        return min(rawLinear, maxPeakSafe).coerceAtLeast(0.05f)
    }

    companion object {
        const val DEFAULT_REFERENCE_LUFS = -18.0f
        const val R128_REFERENCE_LUFS = -23.0f
        private const val MIN_SHIFTED_DB = -18f
        private const val MAX_SHIFTED_DB = 12f

        fun fromMeasuredLoudness(integratedLufs: Float, observedPeak: Float): ReplayGainInfo {
            // Store gain relative to 0 LUFS so computeLinearGain(targetLufs) yields (targetLufs - integratedLufs).
            return ReplayGainInfo(
                trackGainDb = -integratedLufs,
                trackPeak = observedPeak.takeIf { it in 0.01f..4.0f },
                referenceLufs = 0.0f,
                isMeasuredCache = true
            )
        }
    }
}

/**
 * Lightweight, zero-dependency ReplayGain / R128 metadata parser with bounded LRU cache
 * for ID3v2 (MP3), FLAC (Vorbis Comment), OGG Vorbis/Opus, and MP4/M4A freeform atoms.
 */
object ReplayGainParser {

    private const val MAX_HEADER_BYTES = 256 * 1024
    private const val TAIL_SCAN_BYTES = 192 * 1024
    private const val MAX_CACHE_ENTRIES = 256
    private val DB_NUMBER_REGEX = Regex("""([+-]?\d+(?:\.\d+)?)""")

    private val cache = object : LinkedHashMap<String, ReplayGainInfo?>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ReplayGainInfo?>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    fun getCached(cacheKey: String): ReplayGainInfo? = synchronized(cache) { cache[cacheKey] }

    fun hasCached(cacheKey: String): Boolean = synchronized(cache) { cache.containsKey(cacheKey) }

    fun parseForTrack(context: Context, track: Track?): ReplayGainInfo? {
        if (track == null || !track.isLocal) return null
        val path = track.filePath?.takeIf { it.isNotBlank() }
        val key = path ?: track.contentUri?.takeIf { it.isNotBlank() } ?: return null
        synchronized(cache) {
            if (cache.containsKey(key)) return cache[key]
        }

        val parsed = if (path != null) {
            val file = File(path)
            if (file.isFile && file.canRead()) {
                parseFromFile(file)
            } else {
                parseFromUri(context, track.contentUri)
            }
        } else {
            parseFromUri(context, track.contentUri)
        }
        synchronized(cache) {
            cache[key] = parsed
        }
        return parsed
    }

    private fun parseFromUri(context: Context, uriStr: String?): ReplayGainInfo? {
        if (uriStr.isNullOrBlank()) return null
        return runCatching {
            context.contentResolver.openInputStream(Uri.parse(uriStr))?.use { input ->
                val head = readBounded(input, MAX_HEADER_BYTES)
                parseBytes(head)
            }
        }.getOrNull()
    }

    fun parseFromFile(file: File): ReplayGainInfo? = runCatching {
        if (!file.isFile || !file.canRead() || file.length() < 12L) return null
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            val headLen = min(len, MAX_HEADER_BYTES.toLong()).toInt()
            val head = ByteArray(headLen)
            raf.readFully(head)
            parseBytes(head)?.let { return it }

            // MP4/M4A files often place `moov` (and `ilst` metadata) at the end of the file.
            if (len > headLen && isMp4Header(head)) {
                val tailLen = min(len - headLen, TAIL_SCAN_BYTES.toLong()).toInt()
                val tail = ByteArray(tailLen)
                raf.seek(len - tailLen)
                raf.readFully(tail)
                return parseMp4Freeform(tail)
            }
            null
        }
    }.getOrNull()

    fun parseBytes(bytes: ByteArray): ReplayGainInfo? {
        if (bytes.size < 12) return null
        return when {
            startsWithAscii(bytes, 0, "ID3") -> parseId3v2(bytes)
            startsWithAscii(bytes, 0, "fLaC") -> parseFlac(bytes)
            startsWithAscii(bytes, 0, "OggS") -> parseOggComments(bytes)
            isMp4Header(bytes) -> parseMp4Freeform(bytes)
            else -> null
        }
    }

    private fun parseId3v2(bytes: ByteArray): ReplayGainInfo? {
        if (bytes.size < 10) return null
        val majorVersion = bytes[3].toInt() and 0xFF
        if (majorVersion !in 3..4) return null
        val flags = bytes[5].toInt() and 0xFF
        val tagSize = readSynchsafeInt(bytes, 6)
        val endOffset = min(bytes.size, 10 + tagSize)
        var pos = 10
        if ((flags and 0x40) != 0 && pos + 4 <= endOffset) {
            val extSize = if (majorVersion == 4) readSynchsafeInt(bytes, pos) else readBigEndianInt(bytes, pos)
            pos += extSize.coerceAtLeast(4)
        }

        var trackGain: Float? = null
        var albumGain: Float? = null
        var trackPeak: Float? = null

        while (pos + 10 <= endOffset) {
            if (bytes[pos].toInt() == 0) break
            val frameId = String(bytes, pos, 4, Charsets.ISO_8859_1)
            val frameSize = if (majorVersion == 4) {
                readSynchsafeInt(bytes, pos + 4)
            } else {
                readBigEndianInt(bytes, pos + 4)
            }
            pos += 10
            if (frameSize <= 0 || pos + frameSize > endOffset) break

            if (frameId == "TXXX" && frameSize > 2) {
                val (key, value) = decodeId3Txxx(bytes, pos, frameSize)
                if (key != null && value != null) {
                    when (key.trim().uppercase(Locale.ROOT)) {
                        "REPLAYGAIN_TRACK_GAIN", "REPLAYGAIN_TRACK_GAIN_DB" ->
                            parseGainDb(value)?.let { trackGain = it }
                        "REPLAYGAIN_ALBUM_GAIN", "REPLAYGAIN_ALBUM_GAIN_DB" ->
                            parseGainDb(value)?.let { albumGain = it }
                        "REPLAYGAIN_TRACK_PEAK" -> parsePeak(value)?.let { trackPeak = it }
                    }
                }
            }
            pos += frameSize
        }

        val resolvedGain = trackGain ?: albumGain ?: return null
        return ReplayGainInfo(trackGainDb = resolvedGain, trackPeak = trackPeak)
    }

    private fun decodeId3Txxx(bytes: ByteArray, offset: Int, length: Int): Pair<String?, String?> {
        val encoding = bytes[offset].toInt() and 0xFF
        val payloadStart = offset + 1
        val payloadEnd = offset + length
        if (payloadStart >= payloadEnd) return null to null

        return when (encoding) {
            0, 3 -> {
                val charset = if (encoding == 3) Charsets.UTF_8 else Charsets.ISO_8859_1
                var sep = payloadStart
                while (sep < payloadEnd && bytes[sep].toInt() != 0) sep++
                if (sep >= payloadEnd) return null to null
                val desc = String(bytes, payloadStart, sep - payloadStart, charset)
                val valStart = sep + 1
                val valLen = trimNullTail(bytes, valStart, payloadEnd)
                val value = String(bytes, valStart, valLen, charset)
                desc to value
            }
            1, 2 -> {
                var sep = payloadStart
                while (sep + 1 < payloadEnd && !(bytes[sep].toInt() == 0 && bytes[sep + 1].toInt() == 0)) {
                    sep += 2
                }
                if (sep + 1 >= payloadEnd) return null to null
                val charset = if (encoding == 1) Charsets.UTF_16 else Charsets.UTF_16BE
                val desc = decodeUtf16Clean(bytes, payloadStart, sep - payloadStart, charset)
                val valStart = sep + 2
                val value = decodeUtf16Clean(bytes, valStart, payloadEnd - valStart, charset)
                desc to value
            }
            else -> null to null
        }
    }

    private fun decodeUtf16Clean(bytes: ByteArray, offset: Int, length: Int, charset: Charset): String {
        if (length <= 0) return ""
        return String(bytes, offset, length, charset).trim('\u0000', '\uFEFF')
    }

    private fun trimNullTail(bytes: ByteArray, start: Int, end: Int): Int {
        var e = end
        while (e > start && bytes[e - 1].toInt() == 0) e--
        return (e - start).coerceAtLeast(0)
    }

    private fun parseFlac(bytes: ByteArray): ReplayGainInfo? {
        var pos = 4
        while (pos + 4 <= bytes.size) {
            val header = bytes[pos].toInt() and 0xFF
            val isLast = (header and 0x80) != 0
            val blockType = header and 0x7F
            val blockLen = ((bytes[pos + 1].toInt() and 0xFF) shl 16) or
                ((bytes[pos + 2].toInt() and 0xFF) shl 8) or
                (bytes[pos + 3].toInt() and 0xFF)
            pos += 4
            if (blockLen < 0 || pos + blockLen > bytes.size) break
            if (blockType == 4) {
                return parseVorbisCommentBlock(bytes, pos, pos + blockLen)
            }
            pos += blockLen
            if (isLast) break
        }
        return null
    }

    private fun parseOggComments(bytes: ByteArray): ReplayGainInfo? {
        val opusIdx = indexOfAscii(bytes, "OpusTags")
        if (opusIdx >= 0 && opusIdx + 8 < bytes.size) {
            parseVorbisCommentBlock(bytes, opusIdx + 8, bytes.size)?.let { return it }
        }
        val vorbisIdx = indexOfBytes(
            bytes,
            byteArrayOf(0x03, 'v'.code.toByte(), 'o'.code.toByte(), 'r'.code.toByte(), 'b'.code.toByte(), 'i'.code.toByte(), 's'.code.toByte())
        )
        if (vorbisIdx >= 0 && vorbisIdx + 7 < bytes.size) {
            parseVorbisCommentBlock(bytes, vorbisIdx + 7, bytes.size)?.let { return it }
        }
        return null
    }

    private fun parseVorbisCommentBlock(bytes: ByteArray, start: Int, end: Int): ReplayGainInfo? {
        var pos = start
        if (pos + 4 > end) return null
        val vendorLen = readLittleEndianInt(bytes, pos)
        pos += 4
        if (vendorLen < 0 || pos + vendorLen + 4 > end) return null
        pos += vendorLen
        val count = readLittleEndianInt(bytes, pos).coerceIn(0, 512)
        pos += 4

        var trackGain: Float? = null
        var albumGain: Float? = null
        var r128TrackGain: Float? = null
        var trackPeak: Float? = null

        repeat(count) {
            if (pos + 4 > end) return@repeat
            val entryLen = readLittleEndianInt(bytes, pos)
            pos += 4
            if (entryLen <= 0 || pos + entryLen > end) return@repeat
            val entry = String(bytes, pos, entryLen, Charsets.UTF_8)
            pos += entryLen
            val eqIdx = entry.indexOf('=')
            if (eqIdx <= 0) return@repeat
            val key = entry.substring(0, eqIdx).trim().uppercase(Locale.ROOT)
            val value = entry.substring(eqIdx + 1).trim()
            when (key) {
                "REPLAYGAIN_TRACK_GAIN", "REPLAYGAIN_TRACK_GAIN_DB" ->
                    parseGainDb(value)?.let { trackGain = it }
                "REPLAYGAIN_ALBUM_GAIN", "REPLAYGAIN_ALBUM_GAIN_DB" ->
                    parseGainDb(value)?.let { albumGain = it }
                "REPLAYGAIN_TRACK_PEAK" -> parsePeak(value)?.let { trackPeak = it }
                "R128_TRACK_GAIN" -> value.toIntOrNull()?.let { q78 ->
                    r128TrackGain = (q78 / 256.0f).coerceIn(-24f, 18f)
                }
            }
        }

        val rg = trackGain ?: albumGain
        if (rg != null) {
            return ReplayGainInfo(
                trackGainDb = rg,
                trackPeak = trackPeak,
                referenceLufs = ReplayGainInfo.DEFAULT_REFERENCE_LUFS
            )
        }
        val r128 = r128TrackGain ?: return null
        return ReplayGainInfo(
            trackGainDb = r128,
            trackPeak = trackPeak,
            referenceLufs = ReplayGainInfo.R128_REFERENCE_LUFS
        )
    }

    private fun parseMp4Freeform(bytes: ByteArray): ReplayGainInfo? {
        var trackGain: Float? = null
        var albumGain: Float? = null
        var trackPeak: Float? = null

        var pos = 0
        val limit = bytes.size - 16
        while (pos < limit) {
            val idx = indexOfAscii(bytes, "----", start = pos)
            if (idx < 4 || idx + 8 > bytes.size) break
            val boxSize = readBigEndianInt(bytes, idx - 4)
            val boxEnd = if (boxSize in 16..8192 && idx - 4 + boxSize <= bytes.size) {
                idx - 4 + boxSize
            } else {
                min(bytes.size, idx + 512)
            }
            val parsed = parseMp4SingleFreeformBox(bytes, idx + 4, boxEnd)
            if (parsed != null) {
                when (parsed.first.trim().uppercase(Locale.ROOT)) {
                    "REPLAYGAIN_TRACK_GAIN", "REPLAYGAIN_TRACK_GAIN_DB" ->
                        parseGainDb(parsed.second)?.let { trackGain = it }
                    "REPLAYGAIN_ALBUM_GAIN", "REPLAYGAIN_ALBUM_GAIN_DB" ->
                        parseGainDb(parsed.second)?.let { albumGain = it }
                    "REPLAYGAIN_TRACK_PEAK" -> parsePeak(parsed.second)?.let { trackPeak = it }
                }
            }
            pos = idx + 4
        }

        val resolvedGain = trackGain ?: albumGain ?: return null
        return ReplayGainInfo(trackGainDb = resolvedGain, trackPeak = trackPeak)
    }

    private fun parseMp4SingleFreeformBox(bytes: ByteArray, start: Int, end: Int): Pair<String, String>? {
        var pos = start
        var name: String? = null
        var value: String? = null
        while (pos + 8 <= end) {
            val atomSize = readBigEndianInt(bytes, pos)
            if (atomSize < 8 || pos + atomSize > end) break
            val atomType = String(bytes, pos + 4, 4, Charsets.ISO_8859_1)
            when (atomType) {
                "name" -> if (atomSize > 12) {
                    name = String(bytes, pos + 12, atomSize - 12, Charsets.UTF_8)
                }
                "data" -> if (atomSize > 16) {
                    value = String(bytes, pos + 16, atomSize - 16, Charsets.UTF_8)
                }
            }
            pos += atomSize
        }
        return if (name != null && value != null) name to value else null
    }

    internal fun parseGainDb(raw: String): Float? {
        val match = DB_NUMBER_REGEX.find(raw) ?: return null
        return match.groupValues[1].toFloatOrNull()?.coerceIn(-24f, 18f)
    }

    internal fun parsePeak(raw: String): Float? {
        val match = DB_NUMBER_REGEX.find(raw) ?: return null
        return match.groupValues[1].toFloatOrNull()?.takeIf { it in 0.01f..4.0f }
    }

    private fun isMp4Header(bytes: ByteArray): Boolean =
        bytes.size >= 12 && startsWithAscii(bytes, 4, "ftyp")

    private fun startsWithAscii(bytes: ByteArray, offset: Int, text: String): Boolean {
        if (offset < 0 || offset + text.length > bytes.size) return false
        for (i in text.indices) {
            if (bytes[offset + i].toInt() != text[i].code) return false
        }
        return true
    }

    private fun indexOfAscii(bytes: ByteArray, text: String, start: Int = 0): Int {
        val needle = text.toByteArray(Charsets.ISO_8859_1)
        return indexOfBytes(bytes, needle, start)
    }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray, start: Int = 0): Int {
        if (needle.isEmpty() || haystack.size < needle.size) return -1
        val lastStart = haystack.size - needle.size
        var i = start.coerceAtLeast(0)
        while (i <= lastStart) {
            var matched = true
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) {
                    matched = false
                    break
                }
            }
            if (matched) return i
            i++
        }
        return -1
    }

    private fun readSynchsafeInt(bytes: ByteArray, offset: Int): Int {
        return ((bytes[offset].toInt() and 0x7F) shl 21) or
            ((bytes[offset + 1].toInt() and 0x7F) shl 14) or
            ((bytes[offset + 2].toInt() and 0x7F) shl 7) or
            (bytes[offset + 3].toInt() and 0x7F)
    }

    private fun readBigEndianInt(bytes: ByteArray, offset: Int): Int {
        return ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)
    }

    private fun readLittleEndianInt(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun readBounded(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream(min(maxBytes, 32 * 1024))
        val buf = ByteArray(8192)
        var total = 0
        while (total < maxBytes) {
            val toRead = min(buf.size, maxBytes - total)
            val n = input.read(buf, 0, toRead)
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }
}
