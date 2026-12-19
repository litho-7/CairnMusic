package com.litho.cairn.data.local

import com.litho.cairn.data.model.Track
import com.litho.cairn.data.model.TrackSourceType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

class ScanAndMetadataEnhancementTest {

    @Test
    fun shouldExcludeAudioMatchesFoldersAndKeywords() {
        val excludedFolders = listOf("/storage/emulated/0/recordings", "callrecord")
        val excludedKeywords = listOf("录音", "voice_memo")

        assertTrue(
            LocalMediaScanner.shouldExcludeAudio(
                filePath = "/storage/emulated/0/Recordings/2026_01.m4a",
                folderPath = "/storage/emulated/0/Recordings",
                title = "2026_01",
                excludedFoldersLower = excludedFolders,
                excludedKeywordsLower = excludedKeywords
            )
        )
        assertTrue(
            LocalMediaScanner.shouldExcludeAudio(
                filePath = "/storage/emulated/0/Recordings/Sub/meeting.mp3",
                folderPath = "/storage/emulated/0/Recordings/Sub",
                title = "meeting",
                excludedFoldersLower = excludedFolders,
                excludedKeywordsLower = excludedKeywords
            )
        )
        assertTrue(
            LocalMediaScanner.shouldExcludeAudio(
                filePath = "/storage/emulated/0/MIUI/SoundRecorder/CallRecord/a.mp3",
                folderPath = "/storage/emulated/0/MIUI/SoundRecorder/CallRecord",
                title = "Call",
                excludedFoldersLower = excludedFolders,
                excludedKeywordsLower = excludedKeywords
            )
        )
        assertTrue(
            LocalMediaScanner.shouldExcludeAudio(
                filePath = "/storage/emulated/0/Music/会议录音1.mp3",
                folderPath = "/storage/emulated/0/Music",
                title = "会议录音1",
                excludedFoldersLower = excludedFolders,
                excludedKeywordsLower = excludedKeywords
            )
        )
        assertFalse(
            LocalMediaScanner.shouldExcludeAudio(
                filePath = "/storage/emulated/0/Music/Album/Track01.flac",
                folderPath = "/storage/emulated/0/Music/Album",
                title = "Track01",
                excludedFoldersLower = excludedFolders,
                excludedKeywordsLower = excludedKeywords
            )
        )
    }

    @Test
    fun parseFlacStreamInfoDecodesSampleRateChannelsAndBitDepth() {
        val header24_96 = buildFlacStreamInfoHeader(sampleRate = 96_000, channels = 2, bitsPerSample = 24)
        val info24 = CairnTrackMetadataTag.parseFlacStreamInfo(header24_96)
        assertNotNull(info24)
        assertEquals(96_000, info24!!.sampleRateHz)
        assertEquals(2, info24.channelCount)
        assertEquals(24, info24.bitDepth)
        assertEquals("audio/flac", info24.mimeType)

        val header16_44 = buildFlacStreamInfoHeader(sampleRate = 44_100, channels = 2, bitsPerSample = 16)
        val info16 = CairnTrackMetadataTag.parseFlacStreamInfo(header16_44)
        assertNotNull(info16)
        assertEquals(44_100, info16!!.sampleRateHz)
        assertEquals(16, info16.bitDepth)

        assertNull(CairnTrackMetadataTag.parseFlacStreamInfo("ID3\u0003\u0000".toByteArray()))

        // FLAC stream wrapped with a leading ID3v2 header
        val id3Prefix = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0, 0, 0, 0, 4, 0, 0, 0, 0)
        val wrapped = id3Prefix + header24_96
        val infoWrapped = CairnTrackMetadataTag.parseFlacStreamInfo(wrapped)
        assertNotNull(infoWrapped)
        assertEquals(96_000, infoWrapped!!.sampleRateHz)
        assertEquals(24, infoWrapped.bitDepth)
    }

    @Test
    fun parseKeywordsSplitsDelimitersAndDeduplicates() {
        val parsed = com.litho.cairn.ui.settings.LibraryScanSettingsActivity.parseKeywords(
            "录音, CallRecord，Recordings;\nvoice\r\n录音"
        )
        assertEquals(listOf("录音", "CallRecord", "Recordings", "voice"), parsed)
    }

    @Test
    fun writeCairnMarkerEmbedsCoverArtInMp3AndFlac() {
        val dir = kotlin.io.path.createTempDirectory("cairn_cover_tag_test").toFile()
        try {
            val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4, 5, 6)
            val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4)
            assertEquals("image/jpeg", CairnTrackMetadataTag.detectImageMimeType(fakeJpeg))
            assertEquals("image/png", CairnTrackMetadataTag.detectImageMimeType(fakePng))

            val track = Track(
                id = "plugin:wy:12345",
                sourceType = TrackSourceType.PLUGIN,
                pluginId = "wy",
                sourceTrackId = "12345",
                title = "Starlight",
                artist = "Cairn",
                album = "Night"
            )
            val marker = CairnOnlineMarker.fromTrack(track, "super")

            // MP3 ID3v2 APIC test
            val mp3File = File(dir, "test.mp3")
            mp3File.writeBytes(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x64.toByte()) + ByteArray(64))
            assertTrue(CairnTrackMetadataTag.writeCairnMarker(mp3File, marker, track, fakeJpeg, "image/jpeg"))
            val mp3Marker = CairnTrackMetadataTag.readCairnMarker(mp3File)
            assertNotNull(mp3Marker)
            assertEquals("12345", mp3Marker!!.sourceId)
            val apicPayload = findId3Frame(mp3File, "APIC")
            assertNotNull(apicPayload)
            assertEquals(0, apicPayload!![0].toInt())
            val jpegStart = apicPayload.indexOf(0xFF.toByte())
            assertTrue(jpegStart > 0)
            assertArrayEquals(fakeJpeg, apicPayload.copyOfRange(jpegStart, apicPayload.size))

            // FLAC METADATA_BLOCK_PICTURE test
            val flacFile = File(dir, "test.flac")
            flacFile.writeBytes(buildFlacStreamInfoHeader(48_000, 2, 24, isLast = true) + ByteArray(64))
            assertTrue(CairnTrackMetadataTag.writeCairnMarker(flacFile, marker, track, fakePng, "image/png"))
            val flacMarker = CairnTrackMetadataTag.readCairnMarker(flacFile)
            assertNotNull(flacMarker)
            assertEquals("12345", flacMarker!!.sourceId)
            val pictureBlock = findFlacBlock(flacFile, blockType = 6)
            assertNotNull(pictureBlock)
            val picBuf = ByteBuffer.wrap(pictureBlock!!).order(ByteOrder.BIG_ENDIAN)
            assertEquals(3, picBuf.getInt()) // Front cover
            val mimeLen = picBuf.getInt()
            val mimeBytes = ByteArray(mimeLen)
            picBuf.get(mimeBytes)
            assertEquals("image/png", String(mimeBytes, StandardCharsets.US_ASCII))
            picBuf.getInt() // descLen
            picBuf.getInt() // width
            picBuf.getInt() // height
            picBuf.getInt() // depth
            picBuf.getInt() // colors
            val imgLen = picBuf.getInt()
            val imgBytes = ByteArray(imgLen)
            picBuf.get(imgBytes)
            assertArrayEquals(fakePng, imgBytes)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun buildFlacStreamInfoHeader(
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        isLast: Boolean = false
    ): ByteArray {
        val streamInfo = ByteArray(34)
        val b10 = (sampleRate ushr 12) and 0xFF
        val b11 = (sampleRate ushr 4) and 0xFF
        val b12 = ((sampleRate and 0x0F) shl 4) or
            (((channels - 1) and 0x07) shl 1) or
            (((bitsPerSample - 1) ushr 4) and 0x01)
        val b13 = (((bitsPerSample - 1) and 0x0F) shl 4)
        streamInfo[10] = b10.toByte()
        streamInfo[11] = b11.toByte()
        streamInfo[12] = b12.toByte()
        streamInfo[13] = b13.toByte()

        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray(StandardCharsets.US_ASCII))
        out.write((if (isLast) 0x80 else 0x00) or 0)
        out.write(0)
        out.write(0)
        out.write(34)
        out.write(streamInfo)
        return out.toByteArray()
    }

    private fun findId3Frame(file: File, targetId: String): ByteArray? {
        RandomAccessFile(file, "r").use { raf ->
            val header = ByteArray(10)
            raf.readFully(header)
            val tagSize = ((header[6].toInt() and 0x7F) shl 21) or
                ((header[7].toInt() and 0x7F) shl 14) or
                ((header[8].toInt() and 0x7F) shl 7) or
                (header[9].toInt() and 0x7F)
            val end = 10L + tagSize
            while (raf.filePointer + 10 <= end) {
                raf.readFully(header)
                if (header[0].toInt() == 0) break
                val id = String(header, 0, 4, StandardCharsets.US_ASCII)
                val size = ByteBuffer.wrap(header, 4, 4).order(ByteOrder.BIG_ENDIAN).int
                val payload = ByteArray(size)
                raf.readFully(payload)
                if (id == targetId) return payload
            }
        }
        return null
    }

    private fun findFlacBlock(file: File, blockType: Int): ByteArray? {
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(4)
            while (raf.filePointer + 4 <= raf.length()) {
                val h = raf.readUnsignedByte()
                val isLast = (h and 0x80) != 0
                val type = h and 0x7F
                val len = (raf.readUnsignedByte() shl 16) or
                    (raf.readUnsignedByte() shl 8) or
                    raf.readUnsignedByte()
                val data = ByteArray(len)
                raf.readFully(data)
                if (type == blockType) return data
                if (isLast) break
            }
        }
        return null
    }
}
