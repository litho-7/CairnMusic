package com.litho.cairn

import com.litho.cairn.data.model.InstalledPlugin
import com.litho.cairn.data.model.PluginLyricResult
import com.litho.cairn.data.model.ResolvedStream
import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackSourceType
import com.litho.cairn.flavor.OnlineSourceEngine
import com.litho.cairn.lyrics.ByteArraySeekableSource
import com.litho.cairn.lyrics.EmbeddedLyricsReader
import com.litho.cairn.lyrics.LrcParser
import com.litho.cairn.lyrics.LyricsLoader
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

class LocalLyricsAndEmbeddedTagTest {

    private class StubOnlineSourceEngine : OnlineSourceEngine {
        override val isSupported: Boolean = false
        override val plugins: StateFlow<List<InstalledPlugin>> = MutableStateFlow(emptyList())
        override suspend fun reloadPlugins() = Unit
        override suspend fun installPluginScript(
            scriptContent: String,
            fileNameHint: String?,
            sourceUrl: String?
        ): Result<InstalledPlugin> = Result.failure(UnsupportedOperationException())
        override suspend fun setPluginEnabled(pluginId: String, enabled: Boolean) = Unit
        override suspend fun uninstallPlugin(pluginId: String) = Unit
        override suspend fun search(keyword: String, page: Int, platform: String?): List<Track> = emptyList()
        override suspend fun resolveStream(track: Track, quality: String): ResolvedStream? = null
        override suspend fun getLyrics(track: Track): PluginLyricResult? = null
        override fun releaseIdleRuntime() = Unit
    }

    @Test
    fun id3v2TxxxYrcAndTlyricWinOverPlainUslt() {
        val usltFrame = buildId3Frame(
            "USLT",
            byteArrayOf(3, 'c'.code.toByte(), 'h'.code.toByte(), 'i'.code.toByte(), 0) +
                "Plain text line".toByteArray(StandardCharsets.UTF_8)
        )
        val txxxYrc = buildId3Frame(
            "TXXX",
            byteArrayOf(3) +
                "YRC".toByteArray(StandardCharsets.UTF_8) +
                byteArrayOf(0) +
                "[1000,2000](1000,500,0)晴(1500,500,0)天".toByteArray(StandardCharsets.UTF_8)
        )
        val txxxTrans = buildId3Frame(
            "TXXX",
            byteArrayOf(3) +
                "TLYRIC".toByteArray(StandardCharsets.UTF_8) +
                byteArrayOf(0) +
                "[00:01.00]Sunny Day".toByteArray(StandardCharsets.UTF_8)
        )
        val mp3Bytes = buildId3v23Tag(usltFrame, txxxYrc, txxxTrans) + ByteArray(64)

        val embedded = EmbeddedLyricsReader.read(ByteArraySeekableSource(mp3Bytes))
        val parsed = LrcParser.parse(embedded.lrc, embedded.translation, embedded.verbatim)
        assertTrue(parsed.isVerbatim)
        assertEquals(1, parsed.lines.size)
        assertEquals("晴天", parsed.lines[0].text)
        assertEquals("Sunny Day", parsed.lines[0].translation)
        assertEquals(2, parsed.lines[0].words.size)
    }

    @Test
    fun id3v2SyltWordLevelProducesVerbatimLyrics() {
        val syltBody = ByteArrayOutputStream().apply {
            write(3) // UTF-8
            write("eng".toByteArray(StandardCharsets.US_ASCII))
            write(2) // ms timestamp
            write(1) // lyrics
            write(0) // empty description
            // Word 1: "Hel" @ 1000ms
            write("Hel".toByteArray(StandardCharsets.UTF_8))
            write(0)
            write(bigEndianInt(1000))
            // Word 2: "lo\n" @ 1500ms
            write("lo\n".toByteArray(StandardCharsets.UTF_8))
            write(0)
            write(bigEndianInt(1500))
            // Line 2: "World" @ 3000ms
            write("World".toByteArray(StandardCharsets.UTF_8))
            write(0)
            write(bigEndianInt(3000))
        }.toByteArray()

        val mp3Bytes = buildId3v23Tag(buildId3Frame("SYLT", syltBody)) + ByteArray(64)
        val embedded = EmbeddedLyricsReader.read(ByteArraySeekableSource(mp3Bytes))
        val parsed = LrcParser.parse(embedded.lrc, embedded.translation, embedded.verbatim)
        assertTrue(parsed.isVerbatim)
        assertEquals(2, parsed.lines.size)
        assertEquals("Hello", parsed.lines[0].text)
        assertEquals(2, parsed.lines[0].words.size)
        assertEquals(1000L, parsed.lines[0].words[0].startMs)
        assertEquals(1500L, parsed.lines[0].words[1].startMs)
    }

    @Test
    fun flacVorbisPrioritizesYrcOverUnsyncedLyrics() {
        val vorbis = buildVorbisCommentPayload(
            listOf(
                "UNSYNCEDLYRICS=Just plain text",
                "YRC=[2000,1500](2000,500,0)星(2500,1000,0)海",
                "TLYRIC=[00:02.00]Starlight Sea"
            )
        )
        val flacBytes = buildFlacWithVorbis(vorbis)
        val embedded = EmbeddedLyricsReader.read(ByteArraySeekableSource(flacBytes))
        val parsed = LrcParser.parse(embedded.lrc, embedded.translation, embedded.verbatim)
        assertTrue(parsed.isVerbatim)
        assertEquals("星海", parsed.lines[0].text)
        assertEquals("Starlight Sea", parsed.lines[0].translation)
        assertEquals(2, parsed.lines[0].words.size)
    }

    @Test
    fun oggOpusVorbisCommentReadsYrc() {
        val vorbisPayload = buildVorbisCommentPayload(
            listOf("LYRICS=[1000,2000](1000,1000,0)风(2000,1000,0)起")
        )
        val packet = "OpusTags".toByteArray(StandardCharsets.US_ASCII) + vorbisPayload
        val oggBytes = buildSingleOggPage(packet)
        val embedded = EmbeddedLyricsReader.read(ByteArraySeekableSource(oggBytes))
        val parsed = LrcParser.parse(embedded.lrc, embedded.translation, embedded.verbatim)
        assertTrue(parsed.isVerbatim)
        assertEquals("风起", parsed.lines[0].text)
        assertEquals(2, parsed.lines[0].words.size)
    }

    @Test
    fun mp4IlstReadsLyricsAndFreeformYrc() {
        val dataBox = buildMp4DataBox("[1000,2000](1000,500,0)夜(1500,1500,0)空")
        val lyrBox = buildMp4Box(byteArrayOf(0xA9.toByte(), 'l'.code.toByte(), 'y'.code.toByte(), 'r'.code.toByte()), dataBox)
        val ilstBox = buildMp4Box("ilst".toByteArray(StandardCharsets.US_ASCII), lyrBox)
        val metaPayload = ByteArray(4) + ilstBox
        val metaBox = buildMp4Box("meta".toByteArray(StandardCharsets.US_ASCII), metaPayload)
        val udtaBox = buildMp4Box("udta".toByteArray(StandardCharsets.US_ASCII), metaBox)
        val moovBox = buildMp4Box("moov".toByteArray(StandardCharsets.US_ASCII), udtaBox)
        val ftypBox = buildMp4Box("ftyp".toByteArray(StandardCharsets.US_ASCII), "M4A ".toByteArray(StandardCharsets.US_ASCII))
        val mp4Bytes = ftypBox + moovBox

        val embedded = EmbeddedLyricsReader.read(ByteArraySeekableSource(mp4Bytes))
        val parsed = LrcParser.parse(embedded.lrc, embedded.translation, embedded.verbatim)
        assertTrue(parsed.isVerbatim)
        assertEquals("夜空", parsed.lines[0].text)
        assertEquals(2, parsed.lines[0].words.size)
    }

    @Test
    fun lyricsLoaderLoadsSidecarYrcAndEmbeddedYrcOverPlainLrc() = runBlocking {
        val dir = kotlin.io.path.createTempDirectory("cairn_lyric_test").toFile()
        try {
            val loader = LyricsLoader(StubOnlineSourceEngine())

            // Case 1: Case-insensitive .YRC + bilingual .lrc sidecar
            val audio1 = File(dir, "SongOne.flac").apply { writeBytes(ByteArray(32)) }
            File(dir, "SongOne.YRC").writeText("[1000,2000](1000,500,0)Hello (1500,500,0)Cairn")
            File(dir, "SongOne.lrc").writeText("[00:01.00]Hello Cairn\n[00:01.00]你好 Cairn")
            val track1 = Track(
                id = "local:1",
                sourceType = TrackSourceType.LOCAL,
                sourceTrackId = "1",
                title = "SongOne",
                artist = "Artist",
                album = "Album",
                filePath = audio1.absolutePath
            )
            val loaded1 = loader.load(track1)
            assertTrue(loaded1.isVerbatim)
            assertEquals("Hello Cairn", loaded1.lines[0].text)
            assertEquals("你好 Cairn", loaded1.lines[0].translation)

            // Case 2: Embedded YRC inside FLAC beats standard line-only .lrc sidecar
            val vorbis = buildVorbisCommentPayload(
                listOf("YRC=[3000,1500](3000,700,0)山(3700,800,0)海")
            )
            val audio2 = File(dir, "SongTwo.flac").apply { writeBytes(buildFlacWithVorbis(vorbis)) }
            File(dir, "SongTwo.lrc").writeText("[00:03.00]山海")
            val track2 = Track(
                id = "local:2",
                sourceType = TrackSourceType.LOCAL,
                sourceTrackId = "2",
                title = "SongTwo",
                artist = "Artist",
                album = "Album",
                filePath = audio2.absolutePath
            )
            val loaded2 = loader.load(track2)
            assertTrue(loaded2.isVerbatim)
            assertEquals("山海", loaded2.lines[0].text)
            assertEquals(2, loaded2.lines[0].words.size)

            // Case 3: .lrc containing YRC content directly
            val audio3 = File(dir, "SongThree.mp3").apply { writeBytes(ByteArray(32)) }
            File(dir, "SongThree.lrc").writeText("[5000,1000](5000,500,0)光(5500,500,0)芒")
            val track3 = Track(
                id = "local:3",
                sourceType = TrackSourceType.LOCAL,
                sourceTrackId = "3",
                title = "SongThree",
                artist = "Artist",
                album = "Album",
                filePath = audio3.absolutePath
            )
            val loaded3 = loader.load(track3)
            assertTrue(loaded3.isVerbatim)
            assertEquals("光芒", loaded3.lines[0].text)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun lyricsLoaderPairsVerbatimWithExternalTranslationSidecars() = runBlocking {
        val dir = kotlin.io.path.createTempDirectory("cairn_trans_sidecar_test").toFile()
        try {
            val loader = LyricsLoader(StubOnlineSourceEngine())
            val variants = listOf("tlyric", "tlyric.lrc", "tlrc", "trans.lrc", "tr.lrc", "zh.lrc", "zh-cn.lrc")
            for ((idx, transExt) in variants.withIndex()) {
                val base = "Track_$idx"
                val audio = File(dir, "$base.flac").apply { writeBytes(ByteArray(32)) }
                File(dir, "$base.yrc").writeText("[1000,2000](1000,500,0)Star (1500,500,0)light")
                File(dir, "$base.$transExt").writeText("[00:01.00]星光")
                val track = Track(
                    id = "local:trans:$idx",
                    sourceType = TrackSourceType.LOCAL,
                    sourceTrackId = "trans:$idx",
                    title = base,
                    artist = "Artist",
                    album = "Album",
                    filePath = audio.absolutePath
                )
                val loaded = loader.load(track)
                assertTrue("Expected verbatim for $transExt", loaded.isVerbatim)
                assertEquals("Star light", loaded.lines[0].text)
                assertEquals("Expected translation for $transExt", "星光", loaded.lines[0].translation)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun buildId3Frame(id: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(id.toByteArray(StandardCharsets.US_ASCII))
        out.write(bigEndianInt(payload.size))
        out.write(0)
        out.write(0)
        out.write(payload)
        return out.toByteArray()
    }

    private fun buildId3v23Tag(vararg frames: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        for (f in frames) body.write(f)
        val bodyBytes = body.toByteArray()
        val out = ByteArrayOutputStream()
        out.write("ID3".toByteArray(StandardCharsets.US_ASCII))
        out.write(3) // ID3v2.3
        out.write(0)
        out.write(0)
        out.write(encodeSyncSafeInt(bodyBytes.size))
        out.write(bodyBytes)
        return out.toByteArray()
    }

    private fun buildVorbisCommentPayload(comments: List<String>): ByteArray {
        val out = ByteArrayOutputStream()
        val vendor = "CairnTest".toByteArray(StandardCharsets.UTF_8)
        out.write(littleEndianInt(vendor.size))
        out.write(vendor)
        out.write(littleEndianInt(comments.size))
        for (c in comments) {
            val cb = c.toByteArray(StandardCharsets.UTF_8)
            out.write(littleEndianInt(cb.size))
            out.write(cb)
        }
        return out.toByteArray()
    }

    private fun buildFlacWithVorbis(vorbisBlock: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray(StandardCharsets.US_ASCII))
        out.write(0x80 or 4) // isLast + VORBIS_COMMENT
        out.write((vorbisBlock.size ushr 16) and 0xFF)
        out.write((vorbisBlock.size ushr 8) and 0xFF)
        out.write(vorbisBlock.size and 0xFF)
        out.write(vorbisBlock)
        out.write(ByteArray(32))
        return out.toByteArray()
    }

    private fun buildSingleOggPage(packet: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("OggS".toByteArray(StandardCharsets.US_ASCII))
        out.write(0) // version
        out.write(0) // header type
        out.write(ByteArray(8)) // granule pos
        out.write(ByteArray(4)) // serial
        out.write(ByteArray(4)) // page seq
        out.write(ByteArray(4)) // checksum
        val segments = ArrayList<Int>()
        var remaining = packet.size
        while (remaining >= 255) {
            segments.add(255)
            remaining -= 255
        }
        segments.add(remaining)
        out.write(segments.size)
        for (s in segments) out.write(s)
        out.write(packet)
        return out.toByteArray()
    }

    private fun buildMp4Box(type: ByteArray, content: ByteArray): ByteArray {
        val total = 8 + content.size
        val out = ByteArrayOutputStream(total)
        out.write(bigEndianInt(total))
        out.write(type, 0, 4)
        out.write(content)
        return out.toByteArray()
    }

    private fun buildMp4DataBox(text: String): ByteArray {
        val payload = text.toByteArray(StandardCharsets.UTF_8)
        val total = 16 + payload.size
        val out = ByteArrayOutputStream(total)
        out.write(bigEndianInt(total))
        out.write("data".toByteArray(StandardCharsets.US_ASCII))
        out.write(bigEndianInt(1)) // UTF-8
        out.write(bigEndianInt(0)) // locale
        out.write(payload)
        return out.toByteArray()
    }

    private fun encodeSyncSafeInt(value: Int): ByteArray = byteArrayOf(
        ((value ushr 21) and 0x7F).toByte(),
        ((value ushr 14) and 0x7F).toByte(),
        ((value ushr 7) and 0x7F).toByte(),
        (value and 0x7F).toByte()
    )

    private fun bigEndianInt(v: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(v).array()

    private fun littleEndianInt(v: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
}
