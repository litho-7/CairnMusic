package com.litho.cairn.lyrics

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.Locale

data class EmbeddedLyricsResult(
    val lrc: String? = null,
    val translation: String? = null,
    val verbatim: String? = null
) {
    val isEmpty: Boolean
        get() = lrc.isNullOrBlank() && translation.isNullOrBlank() && verbatim.isNullOrBlank()
}

interface SeekableByteSource : Closeable {
    val length: Long
    var position: Long
    fun read(buffer: ByteArray, offset: Int, count: Int): Int

    fun readFully(buffer: ByteArray) {
        var total = 0
        while (total < buffer.size) {
            val read = read(buffer, total, buffer.size - total)
            if (read <= 0) throw java.io.EOFException("Unexpected EOF")
            total += read
        }
    }

    fun readUnsignedByte(): Int {
        val single = ByteArray(1)
        val read = read(single, 0, 1)
        if (read != 1) throw java.io.EOFException("Unexpected EOF")
        return single[0].toInt() and 0xFF
    }

    fun readInt(): Int {
        val buf = ByteArray(4)
        readFully(buf)
        return ((buf[0].toInt() and 0xFF) shl 24) or
            ((buf[1].toInt() and 0xFF) shl 16) or
            ((buf[2].toInt() and 0xFF) shl 8) or
            (buf[3].toInt() and 0xFF)
    }

    fun skipBytes(count: Int) {
        if (count > 0) {
            position = (position + count).coerceAtMost(length)
        }
    }
}

class RandomAccessFileSource(private val raf: RandomAccessFile) : SeekableByteSource {
    override val length: Long get() = raf.length()
    override var position: Long
        get() = raf.filePointer
        set(value) {
            raf.seek(value.coerceIn(0L, length))
        }

    override fun read(buffer: ByteArray, offset: Int, count: Int): Int = raf.read(buffer, offset, count)
    override fun close() = raf.close()
}

class FileChannelSource(private val channel: FileChannel, private val owner: Closeable? = null) : SeekableByteSource {
    override val length: Long get() = channel.size()
    override var position: Long
        get() = channel.position()
        set(value) {
            channel.position(value.coerceIn(0L, length))
        }

    override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
        val bb = ByteBuffer.wrap(buffer, offset, count)
        return channel.read(bb)
    }

    override fun close() {
        runCatching { channel.close() }
        runCatching { owner?.close() }
    }
}

class ByteArraySeekableSource(private val data: ByteArray) : SeekableByteSource {
    override val length: Long get() = data.size.toLong()
    override var position: Long = 0L

    override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
        val pos = position.toInt()
        if (pos >= data.size) return -1
        val toRead = minOf(count, data.size - pos)
        System.arraycopy(data, pos, buffer, offset, toRead)
        position += toRead
        return toRead
    }

    override fun readUnsignedByte(): Int {
        val pos = position.toInt()
        if (pos >= data.size) throw java.io.EOFException("Unexpected EOF")
        position = pos + 1L
        return data[pos].toInt() and 0xFF
    }

    override fun readInt(): Int {
        val pos = position.toInt()
        if (pos + 4 > data.size) throw java.io.EOFException("Unexpected EOF")
        position = pos + 4L
        return ((data[pos].toInt() and 0xFF) shl 24) or
            ((data[pos + 1].toInt() and 0xFF) shl 16) or
            ((data[pos + 2].toInt() and 0xFF) shl 8) or
            (data[pos + 3].toInt() and 0xFF)
    }

    override fun close() {}
}

internal class BufferedSeekableSource(
    private val delegate: SeekableByteSource,
    bufferSize: Int = 8192
) : SeekableByteSource {
    private val buf = ByteArray(bufferSize)
    private var bufStart = 0L
    private var bufLen = 0
    private var logicalPos = delegate.position

    override val length: Long get() = delegate.length

    override var position: Long
        get() = logicalPos
        set(value) {
            logicalPos = value.coerceIn(0L, length)
        }

    private fun refill(): Boolean {
        delegate.position = logicalPos
        bufStart = logicalPos
        val n = delegate.read(buf, 0, buf.size)
        if (n <= 0) {
            bufLen = 0
            return false
        }
        bufLen = n
        return true
    }

    override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
        if (count <= 0) return 0
        if (logicalPos >= length) return -1
        var totalRead = 0
        while (totalRead < count && logicalPos < length) {
            val offsetInBuf = logicalPos - bufStart
            if (offsetInBuf in 0 until bufLen.toLong()) {
                val avail = bufLen - offsetInBuf.toInt()
                val toCopy = minOf(avail, count - totalRead)
                System.arraycopy(buf, offsetInBuf.toInt(), buffer, offset + totalRead, toCopy)
                logicalPos += toCopy
                totalRead += toCopy
            } else if (count - totalRead >= buf.size) {
                delegate.position = logicalPos
                val n = delegate.read(buffer, offset + totalRead, count - totalRead)
                if (n <= 0) break
                logicalPos += n
                totalRead += n
            } else {
                if (!refill()) break
            }
        }
        return if (totalRead == 0) -1 else totalRead
    }

    override fun readUnsignedByte(): Int {
        val offsetInBuf = logicalPos - bufStart
        if (offsetInBuf !in 0 until bufLen.toLong()) {
            if (!refill()) throw java.io.EOFException("Unexpected EOF")
        }
        val b = buf[(logicalPos - bufStart).toInt()].toInt() and 0xFF
        logicalPos++
        return b
    }

    override fun readInt(): Int {
        val offsetInBuf = logicalPos - bufStart
        if (offsetInBuf in 0..(bufLen - 4).toLong()) {
            val idx = offsetInBuf.toInt()
            logicalPos += 4L
            return ((buf[idx].toInt() and 0xFF) shl 24) or
                ((buf[idx + 1].toInt() and 0xFF) shl 16) or
                ((buf[idx + 2].toInt() and 0xFF) shl 8) or
                (buf[idx + 3].toInt() and 0xFF)
        }
        return super.readInt()
    }

    override fun close() = delegate.close()
}

/**
 * Header-only embedded lyric extractor supporting ID3v2 (MP3, including USLT, SYLT, and TXXX),
 * FLAC Vorbis Comments, Ogg Vorbis/Opus comments, and MP4/M4A atoms (`©lyr` and `----` tags).
 */
object EmbeddedLyricsReader {

    private const val MAX_LYRIC_BYTES = 512 * 1024
    private const val MAX_TAG_HEADER_BYTES = 4 * 1024 * 1024
    private const val MAX_OGG_SCAN_BYTES = 512 * 1024L

    private val VERBATIM_KEYS = setOf("YRC", "QRC", "KRC", "VERBATIM")
    private val TRANSLATION_KEYS = setOf("TLYRIC", "TRANSLATION", "TRANS", "TLRC")
    private val LYRIC_KEYS = setOf(
        "YRC", "QRC", "KRC", "VERBATIM",
        "SYNCEDLYRICS", "SYNCED LYRICS",
        "LYRICS", "LYRIC", "LRC",
        "UNSYNCEDLYRICS", "UNSYNCED LYRICS",
        "TLYRIC", "TRANSLATION", "TRANS", "TLRC"
    )
    private val TIME_TAG_DETECT_REGEX = Regex("""\[\d{1,3}:\d{2}(?:[.:]\d{1,3})?]""")

    private data class TagCandidate(
        val key: String,
        val value: String,
        val priorityBias: Int = 0
    )

    fun read(file: File): EmbeddedLyricsResult {
        if (!file.isFile || !file.canRead() || file.length() < 12) return EmbeddedLyricsResult()
        return RandomAccessFileSource(RandomAccessFile(file, "r")).use { read(it) }
    }

    fun read(source: SeekableByteSource): EmbeddedLyricsResult {
        if (source.length < 12) return EmbeddedLyricsResult()
        val buffered = if (source is ByteArraySeekableSource || source is BufferedSeekableSource) {
            source
        } else {
            BufferedSeekableSource(source)
        }
        val candidates = ArrayList<TagCandidate>(4)

        val head = ByteArray(8)
        buffered.position = 0L
        buffered.readFully(head)

        when {
            head[0] == 'I'.code.toByte() && head[1] == 'D'.code.toByte() && head[2] == '3'.code.toByte() -> {
                val id3End = readId3v2(buffered, candidates)
                // Some FLAC files have an ID3v2 header prepended before fLaC
                if (id3End > 0 && id3End + 4 <= buffered.length) {
                    buffered.position = id3End
                    val afterId3 = ByteArray(4)
                    buffered.readFully(afterId3)
                    if (isFourCc(afterId3, 'f', 'L', 'a', 'C')) {
                        readFlac(buffered, id3End, candidates)
                    }
                }
            }
            isFourCc(head, 'f', 'L', 'a', 'C') -> readFlac(buffered, 0L, candidates)
            isFourCc(head, 'O', 'g', 'g', 'S') -> readOgg(buffered, candidates)
            head[4] == 'f'.code.toByte() && head[5] == 't'.code.toByte() &&
                head[6] == 'y'.code.toByte() && head[7] == 'p'.code.toByte() -> readMp4(buffered, candidates)
        }

        return assembleResult(candidates)
    }

    private fun isFourCc(bytes: ByteArray, c0: Char, c1: Char, c2: Char, c3: Char): Boolean {
        return bytes[0] == c0.code.toByte() &&
            bytes[1] == c1.code.toByte() &&
            bytes[2] == c2.code.toByte() &&
            bytes[3] == c3.code.toByte()
    }

    private fun assembleResult(candidates: List<TagCandidate>): EmbeddedLyricsResult {
        if (candidates.isEmpty()) return EmbeddedLyricsResult()

        var translation: String? = null
        val verbatimCandidates = ArrayList<Pair<Int, String>>()
        val syncedLrcCandidates = ArrayList<Pair<Int, String>>()
        val plainCandidates = ArrayList<String>()

        for (item in candidates) {
            val upperKey = item.key.trim().uppercase(Locale.US)
            val text = item.value.trim()
            if (text.isEmpty()) continue

            if (upperKey in TRANSLATION_KEYS) {
                if (translation == null) translation = text
                continue
            }

            if (upperKey in VERBATIM_KEYS || LrcParser.looksLikeVerbatim(text)) {
                val rank = when (upperKey) {
                    "YRC" -> 100
                    "QRC" -> 95
                    "KRC" -> 90
                    "VERBATIM" -> 85
                    else -> 80
                } + item.priorityBias
                verbatimCandidates.add(rank to text)
            } else if (TIME_TAG_DETECT_REGEX.containsMatchIn(text)) {
                val rank = when (upperKey) {
                    "SYNCEDLYRICS", "SYNCED LYRICS", "SYLT" -> 60
                    "LYRICS", "LYRIC", "LRC" -> 50
                    else -> 40
                } + item.priorityBias
                syncedLrcCandidates.add(rank to text)
            } else {
                plainCandidates.add(text)
            }
        }

        val bestVerbatim = verbatimCandidates.maxByOrNull { it.first }?.second
        val bestLrc = syncedLrcCandidates.maxByOrNull { it.first }?.second
            ?: plainCandidates.firstOrNull()

        return EmbeddedLyricsResult(
            lrc = bestLrc,
            translation = translation,
            verbatim = bestVerbatim
        )
    }

    private fun readId3v2(source: SeekableByteSource, out: MutableList<TagCandidate>): Long {
        source.position = 3L
        val versionMajor = source.readUnsignedByte()
        source.readUnsignedByte() // revision
        val flags = source.readUnsignedByte()
        val tagSize = readSyncSafeInt(source)
        if (tagSize <= 0 || tagSize > MAX_TAG_HEADER_BYTES) return -1L

        val endPos = (10L + tagSize).coerceAtMost(source.length)
        val globalUnsync = (flags and 0x80) != 0

        if ((flags and 0x40) != 0 && versionMajor >= 3) {
            val extSize = if (versionMajor >= 4) readSyncSafeInt(source) else source.readInt()
            if (extSize > 4 && source.position + extSize - 4 <= endPos) {
                source.skipBytes(extSize - 4)
            }
        }

        val scratch = ByteArray(4)
        if (versionMajor == 2) {
            val id3v22 = ByteArray(3)
            while (source.position + 6 <= endPos) {
                source.readFully(id3v22)
                if (id3v22[0].toInt() == 0) break
                val isUlt = id3v22[0] == 'U'.code.toByte() && id3v22[1] == 'L'.code.toByte() && id3v22[2] == 'T'.code.toByte()
                val isTxx = id3v22[0] == 'T'.code.toByte() && id3v22[1] == 'X'.code.toByte() && id3v22[2] == 'X'.code.toByte()
                val frameSize = (source.readUnsignedByte() shl 16) or
                    (source.readUnsignedByte() shl 8) or
                    source.readUnsignedByte()
                if (frameSize <= 0 || source.position + frameSize > endPos) break
                if ((isUlt || isTxx) && frameSize <= MAX_LYRIC_BYTES) {
                    val rawPayload = ByteArray(frameSize)
                    source.readFully(rawPayload)
                    val payload = if (globalUnsync) deunsynchronize(rawPayload) else rawPayload
                    if (isUlt) {
                        decodeUsltPayload(payload)?.let { out.add(TagCandidate("USLT", it)) }
                    } else {
                        decodeTxxxPayload(payload)?.let { (desc, value) ->
                            maybeAddTxxxCandidate(desc, value, out)
                        }
                    }
                } else {
                    source.position = source.position + frameSize
                }
            }
            return endPos
        }

        while (source.position + 10 <= endPos) {
            source.readFully(scratch)
            if (scratch[0].toInt() == 0) break
            val isUslt = isFourCc(scratch, 'U', 'S', 'L', 'T')
            val isTxxx = !isUslt && isFourCc(scratch, 'T', 'X', 'X', 'X')
            val isSylt = !isUslt && !isTxxx && isFourCc(scratch, 'S', 'Y', 'L', 'T')
            val frameSize = if (versionMajor >= 4) readSyncSafeInt(source) else source.readInt()
            source.readUnsignedByte() // status flags
            val formatFlags = source.readUnsignedByte()

            if (frameSize <= 0 || source.position + frameSize > endPos) break

            if ((isUslt || isTxxx || isSylt) && frameSize <= MAX_LYRIC_BYTES) {
                val rawPayload = ByteArray(frameSize)
                source.readFully(rawPayload)
                val hasDataLengthIndicator = versionMajor >= 4 && (formatFlags and 0x01) != 0
                val frameUnsync = globalUnsync || (versionMajor >= 4 && (formatFlags and 0x02) != 0)
                var payload = if (hasDataLengthIndicator && rawPayload.size > 4) {
                    rawPayload.copyOfRange(4, rawPayload.size)
                } else {
                    rawPayload
                }
                if (frameUnsync) {
                    payload = deunsynchronize(payload)
                }

                when {
                    isUslt -> decodeUsltPayload(payload)?.let { out.add(TagCandidate("USLT", it)) }
                    isTxxx -> decodeTxxxPayload(payload)?.let { (desc, value) ->
                        maybeAddTxxxCandidate(desc, value, out)
                    }
                    else -> decodeSyltPayload(payload)?.let { (isVerbatim, text) ->
                        val key = if (isVerbatim) "VERBATIM" else "SYLT"
                        out.add(TagCandidate(key, text, priorityBias = 5))
                    }
                }
            } else {
                source.position = source.position + frameSize
            }
        }
        return endPos
    }

    private fun maybeAddTxxxCandidate(desc: String, value: String, out: MutableList<TagCandidate>) {
        val trimmedVal = value.trim()
        if (trimmedVal.isEmpty()) return
        val normalizedDesc = desc.trim().uppercase(Locale.US)
        if (normalizedDesc in LYRIC_KEYS || LrcParser.looksLikeVerbatim(trimmedVal)) {
            val key = if (normalizedDesc.isEmpty()) "LYRICS" else normalizedDesc
            out.add(TagCandidate(key, trimmedVal, priorityBias = 10))
        }
    }

    private fun deunsynchronize(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(bytes.size)
        var i = 0
        while (i < bytes.size) {
            val b = bytes[i]
            out.write(b.toInt())
            if (b == 0xFF.toByte() && i + 1 < bytes.size && bytes[i + 1] == 0x00.toByte()) {
                i += 2
            } else {
                i++
            }
        }
        return out.toByteArray()
    }

    private fun decodeUsltPayload(payload: ByteArray): String? {
        if (payload.size <= 4) return null
        val encoding = payload[0].toInt() and 0xFF
        val charset = id3Charset(encoding)
        val bodyOffset = skipNullTerminated(payload, 4, isUtf16Encoding(encoding))
        if (bodyOffset >= payload.size) return null
        return String(payload, bodyOffset, payload.size - bodyOffset, charset)
            .trim()
            .takeIf { it.isNotEmpty() }
    }

    private fun decodeTxxxPayload(payload: ByteArray): Pair<String, String>? {
        if (payload.size < 2) return null
        val encoding = payload[0].toInt() and 0xFF
        val charset = id3Charset(encoding)
        val isUtf16 = isUtf16Encoding(encoding)
        val valOffset = skipNullTerminated(payload, 1, isUtf16)
        val descEnd = if (isUtf16) (valOffset - 2).coerceAtLeast(1) else (valOffset - 1).coerceAtLeast(1)
        val desc = if (descEnd > 1) String(payload, 1, descEnd - 1, charset).trim() else ""
        if (valOffset >= payload.size) return null
        val value = String(payload, valOffset, payload.size - valOffset, charset).trim()
        if (value.isEmpty()) return null
        return desc to value
    }

    private fun decodeSyltPayload(payload: ByteArray): Pair<Boolean, String>? {
        if (payload.size < 8) return null
        val encoding = payload[0].toInt() and 0xFF
        val timestampFormat = payload[4].toInt() and 0xFF
        if (timestampFormat != 2) return null // 2 = milliseconds
        val charset = id3Charset(encoding)
        val isUtf16 = isUtf16Encoding(encoding)
        var pos = skipNullTerminated(payload, 6, isUtf16)
        if (pos >= payload.size) return null

        val entries = ArrayList<Pair<Long, String>>()
        while (pos < payload.size) {
            val textStart = pos
            val nextPos = skipNullTerminated(payload, pos, isUtf16)
            val textEnd = if (isUtf16) (nextPos - 2).coerceAtLeast(textStart) else (nextPos - 1).coerceAtLeast(textStart)
            if (nextPos + 4 > payload.size) break
            val token = String(payload, textStart, textEnd - textStart, charset)
            val ts = ((payload[nextPos].toLong() and 0xFF) shl 24) or
                ((payload[nextPos + 1].toLong() and 0xFF) shl 16) or
                ((payload[nextPos + 2].toLong() and 0xFF) shl 8) or
                (payload[nextPos + 3].toLong() and 0xFF)
            entries.add(ts to token)
            pos = nextPos + 4
        }
        if (entries.isEmpty()) return null

        val hasNewlineSplits = entries.any { (_, text) -> text.contains('\n') || text.contains('\r') }
        if (!hasNewlineSplits) {
            val lrc = buildString {
                for ((ts, text) in entries) {
                    val clean = text.trim()
                    if (clean.isNotEmpty()) {
                        append(formatLrcTimestamp(ts)).append(clean).append('\n')
                    }
                }
            }
            return lrc.takeIf { it.isNotBlank() }?.let { false to it }
        }

        // Group syllable/word entries separated by newlines into enhanced LRC lines
        val lines = ArrayList<MutableList<Pair<Long, String>>>()
        var currentLine = ArrayList<Pair<Long, String>>()
        for ((ts, rawToken) in entries) {
            val normalized = rawToken.replace("\r\n", "\n").replace('\r', '\n')
            val parts = normalized.split('\n')
            for (idx in parts.indices) {
                if (idx > 0 && currentLine.isNotEmpty()) {
                    lines.add(currentLine)
                    currentLine = ArrayList()
                }
                val seg = parts[idx]
                if (seg.isNotEmpty()) {
                    currentLine.add(ts to seg)
                }
            }
        }
        if (currentLine.isNotEmpty()) lines.add(currentLine)

        val isVerbatim = lines.any { it.size > 1 }
        val sb = StringBuilder()
        for (lineWords in lines) {
            if (lineWords.isEmpty()) continue
            val lineStart = lineWords.first().first
            sb.append(formatLrcTimestamp(lineStart))
            if (lineWords.size == 1) {
                sb.append(lineWords[0].second.trim())
            } else {
                for ((wTs, wText) in lineWords) {
                    sb.append(formatEnhancedTag(wTs)).append(wText)
                }
            }
            sb.append('\n')
        }
        return sb.toString().takeIf { it.isNotBlank() }?.let { isVerbatim to it }
    }

    private fun readFlac(source: SeekableByteSource, startOffset: Long, out: MutableList<TagCandidate>) {
        source.position = startOffset + 4L
        while (source.position + 4 <= source.length) {
            val header = source.readUnsignedByte()
            val isLast = (header and 0x80) != 0
            val blockType = header and 0x7F
            val length = (source.readUnsignedByte() shl 16) or
                (source.readUnsignedByte() shl 8) or
                source.readUnsignedByte()

            if (length < 0 || source.position + length > source.length) break

            if (blockType == 4 && length in 8..MAX_TAG_HEADER_BYTES) {
                val data = ByteArray(length)
                source.readFully(data)
                parseVorbisCommentBlock(data, out)
            } else {
                source.position = source.position + length
            }
            if (isLast) break
        }
    }

    private fun readOgg(source: SeekableByteSource, out: MutableList<TagCandidate>) {
        source.position = 0L
        val packetStream = ByteArrayOutputStream()
        val scanLimit = minOf(source.length, MAX_OGG_SCAN_BYTES)
        var pageCount = 0

        while (source.position + 27 <= scanLimit && pageCount < 64) {
            val header = ByteArray(27)
            source.readFully(header)
            if (header[0] != 'O'.code.toByte() ||
                header[1] != 'g'.code.toByte() ||
                header[2] != 'g'.code.toByte() ||
                header[3] != 'S'.code.toByte()
            ) {
                break
            }
            pageCount++
            val headerType = header[5].toInt() and 0xFF
            val isContinued = (headerType and 0x01) != 0
            val pageSegments = header[26].toInt() and 0xFF
            if (source.position + pageSegments > scanLimit) break

            val laceTable = ByteArray(pageSegments)
            source.readFully(laceTable)

            var totalBody = 0
            for (seg in laceTable) totalBody += seg.toInt() and 0xFF
            if (source.position + totalBody > source.length) break

            if (!isContinued) {
                if (packetStream.size() > 0) {
                    if (tryParseOggCommentPacket(packetStream.toByteArray(), out)) return
                    packetStream.reset()
                }
            }

            if (packetStream.size() + totalBody <= MAX_TAG_HEADER_BYTES) {
                val body = ByteArray(totalBody)
                source.readFully(body)
                var offset = 0
                for (segByte in laceTable) {
                    val segLen = segByte.toInt() and 0xFF
                    packetStream.write(body, offset, segLen)
                    offset += segLen
                    if (segLen < 255) {
                        val packet = packetStream.toByteArray()
                        packetStream.reset()
                        if (tryParseOggCommentPacket(packet, out)) return
                    }
                }
            } else {
                source.position = source.position + totalBody
                packetStream.reset()
            }
        }
    }

    private fun tryParseOggCommentPacket(packet: ByteArray, out: MutableList<TagCandidate>): Boolean {
        if (packet.size >= 7 &&
            packet[0] == 0x03.toByte() &&
            String(packet, 1, 6, StandardCharsets.US_ASCII) == "vorbis"
        ) {
            parseVorbisCommentBlock(packet, out, startOffset = 7)
            return true
        }
        if (packet.size >= 8 && String(packet, 0, 8, StandardCharsets.US_ASCII) == "OpusTags") {
            parseVorbisCommentBlock(packet, out, startOffset = 8)
            return true
        }
        return false
    }

    private fun parseVorbisCommentBlock(
        data: ByteArray,
        out: MutableList<TagCandidate>,
        startOffset: Int = 0
    ) {
        var pos = startOffset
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
        if (vendorLen < 0 || pos + vendorLen > data.size) return
        pos += vendorLen

        val commentCount = readLittleEndianInt()
        if (commentCount <= 0) return

        for (i in 0 until commentCount) {
            val len = readLittleEndianInt()
            if (len < 0 || pos + len > data.size) break
            val comment = String(data, pos, len, StandardCharsets.UTF_8)
            pos += len
            val eqIndex = comment.indexOf('=')
            if (eqIndex > 0) {
                val key = comment.substring(0, eqIndex).trim().uppercase(Locale.US)
                val value = comment.substring(eqIndex + 1).trim()
                if (value.isNotEmpty() && (key in LYRIC_KEYS || LrcParser.looksLikeVerbatim(value))) {
                    out.add(TagCandidate(key, value))
                }
            }
        }
    }

    private fun readMp4(source: SeekableByteSource, out: MutableList<TagCandidate>) {
        source.position = 0L
        scanMp4Containers(source, 0L, source.length, out)
    }

    private fun scanMp4Containers(
        source: SeekableByteSource,
        start: Long,
        end: Long,
        out: MutableList<TagCandidate>
    ) {
        var pos = start
        val typeBytes = ByteArray(4)
        while (pos + 8 <= end) {
            source.position = pos
            val rawSize = source.readInt().toLong() and 0xFFFFFFFFL
            source.readFully(typeBytes)

            var headerSize = 8L
            var boxSize = rawSize
            if (rawSize == 1L) {
                if (pos + 16 > end) break
                val hi = source.readInt().toLong() and 0xFFFFFFFFL
                val lo = source.readInt().toLong() and 0xFFFFFFFFL
                boxSize = (hi shl 32) or lo
                headerSize = 16L
            } else if (rawSize == 0L) {
                boxSize = end - pos
            }

            if (boxSize < headerSize || pos + boxSize > end) break
            val contentStart = pos + headerSize
            val contentEnd = pos + boxSize

            when {
                isFourCc(typeBytes, 'm', 'o', 'o', 'v') ||
                    isFourCc(typeBytes, 'u', 'd', 't', 'a') ->
                    scanMp4Containers(source, contentStart, contentEnd, out)
                isFourCc(typeBytes, 'm', 'e', 't', 'a') ->
                    if (contentStart + 4 <= contentEnd) {
                        scanMp4Containers(source, contentStart + 4L, contentEnd, out)
                    }
                isFourCc(typeBytes, 'i', 'l', 's', 't') ->
                    readMp4Ilst(source, contentStart, contentEnd, out)
            }
            pos = contentEnd
        }
    }

    private fun readMp4Ilst(
        source: SeekableByteSource,
        start: Long,
        end: Long,
        out: MutableList<TagCandidate>
    ) {
        var pos = start
        val typeBytes = ByteArray(4)
        while (pos + 8 <= end) {
            source.position = pos
            val boxSize = source.readInt().toLong() and 0xFFFFFFFFL
            source.readFully(typeBytes)
            if (boxSize < 8L || pos + boxSize > end) break
            val contentStart = pos + 8L
            val contentEnd = pos + boxSize

            val isLyr = typeBytes[0] == 0xA9.toByte() &&
                typeBytes[1] == 'l'.code.toByte() &&
                typeBytes[2] == 'y'.code.toByte() &&
                typeBytes[3] == 'r'.code.toByte()
            val isFreeform = !isLyr && isFourCc(typeBytes, '-', '-', '-', '-')

            if (isLyr) {
                readMp4DataAtoms(source, contentStart, contentEnd)?.let { text ->
                    out.add(TagCandidate("LYRICS", text))
                }
            } else if (isFreeform && (contentEnd - contentStart) <= MAX_TAG_HEADER_BYTES) {
                readMp4FreeformTag(source, contentStart, contentEnd)?.let { (name, value) ->
                    val upperName = name.trim().uppercase(Locale.US)
                    if (upperName in LYRIC_KEYS || LrcParser.looksLikeVerbatim(value)) {
                        out.add(TagCandidate(upperName.ifEmpty { "LYRICS" }, value, priorityBias = 10))
                    }
                }
            }
            pos = contentEnd
        }
    }

    private fun readMp4DataAtoms(source: SeekableByteSource, start: Long, end: Long): String? {
        var pos = start
        val typeBytes = ByteArray(4)
        while (pos + 8 <= end) {
            source.position = pos
            val boxSize = source.readInt().toLong() and 0xFFFFFFFFL
            source.readFully(typeBytes)
            if (boxSize < 8L || pos + boxSize > end) break
            if (isFourCc(typeBytes, 'd', 'a', 't', 'a') && boxSize > 16L && boxSize - 16L <= MAX_LYRIC_BYTES) {
                val typeIndicator = source.readInt() and 0x00FFFFFF
                source.readInt() // locale
                val dataLen = (boxSize - 16L).toInt()
                val payload = ByteArray(dataLen)
                source.readFully(payload)
                val charset = if (typeIndicator == 2) StandardCharsets.UTF_16BE else StandardCharsets.UTF_8
                return String(payload, charset).trim().takeIf { it.isNotEmpty() }
            }
            pos += boxSize
        }
        return null
    }

    private fun readMp4FreeformTag(
        source: SeekableByteSource,
        start: Long,
        end: Long
    ): Pair<String, String>? {
        var pos = start
        var name: String? = null
        var value: String? = null
        val typeBytes = ByteArray(4)
        while (pos + 8 <= end) {
            source.position = pos
            val boxSize = source.readInt().toLong() and 0xFFFFFFFFL
            source.readFully(typeBytes)
            if (boxSize < 8L || pos + boxSize > end) break
            if (isFourCc(typeBytes, 'n', 'a', 'm', 'e') && boxSize > 12L && boxSize <= 1024L) {
                source.readInt() // version + flags
                val payload = ByteArray((boxSize - 12L).toInt())
                source.readFully(payload)
                name = String(payload, StandardCharsets.UTF_8).trim()
            } else if (isFourCc(typeBytes, 'd', 'a', 't', 'a') && boxSize > 16L && boxSize - 16L <= MAX_LYRIC_BYTES) {
                val typeIndicator = source.readInt() and 0x00FFFFFF
                source.readInt() // locale
                val payload = ByteArray((boxSize - 16L).toInt())
                source.readFully(payload)
                val charset = if (typeIndicator == 2) StandardCharsets.UTF_16BE else StandardCharsets.UTF_8
                value = String(payload, charset).trim().takeIf { it.isNotEmpty() }
            }
            pos += boxSize
        }
        return if (!name.isNullOrBlank() && !value.isNullOrBlank()) name to value else null
    }

    private fun isUtf16Encoding(encoding: Int): Boolean = encoding == 1 || encoding == 2

    private fun id3Charset(encoding: Int): Charset = when (encoding) {
        0 -> StandardCharsets.ISO_8859_1
        1 -> StandardCharsets.UTF_16
        2 -> StandardCharsets.UTF_16BE
        3 -> StandardCharsets.UTF_8
        else -> StandardCharsets.UTF_8
    }

    private fun skipNullTerminated(data: ByteArray, start: Int, twoByteNull: Boolean): Int {
        var offset = start
        if (twoByteNull) {
            while (offset + 1 < data.size) {
                if (data[offset].toInt() == 0 && data[offset + 1].toInt() == 0) {
                    return offset + 2
                }
                offset += 2
            }
        } else {
            while (offset < data.size) {
                if (data[offset].toInt() == 0) {
                    return offset + 1
                }
                offset += 1
            }
        }
        return data.size
    }

    private fun readSyncSafeInt(source: SeekableByteSource): Int {
        val b0 = source.readUnsignedByte()
        val b1 = source.readUnsignedByte()
        val b2 = source.readUnsignedByte()
        val b3 = source.readUnsignedByte()
        return ((b0 and 0x7F) shl 21) or
            ((b1 and 0x7F) shl 14) or
            ((b2 and 0x7F) shl 7) or
            (b3 and 0x7F)
    }

    private fun formatLrcTimestamp(ms: Long): String {
        val clamped = ms.coerceAtLeast(0L)
        val min = clamped / 60_000L
        val sec = (clamped % 60_000L) / 1_000L
        val mil = clamped % 1_000L
        return String.format(Locale.US, "[%02d:%02d.%03d]", min, sec, mil)
    }

    private fun formatEnhancedTag(ms: Long): String {
        val clamped = ms.coerceAtLeast(0L)
        val min = clamped / 60_000L
        val sec = (clamped % 60_000L) / 1_000L
        val mil = clamped % 1_000L
        return String.format(Locale.US, "<%02d:%02d.%03d>", min, sec, mil)
    }
}
