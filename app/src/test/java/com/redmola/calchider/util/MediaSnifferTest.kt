package com.redmola.calchider.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class MediaSnifferTest {

    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    private fun withAscii(prefix: ByteArray, offset: Int, text: String, totalSize: Int = 64): ByteArray {
        val result = ByteArray(totalSize)
        prefix.copyInto(result, 0, 0, minOf(prefix.size, totalSize))
        text.toByteArray(Charsets.ISO_8859_1).copyInto(result, offset, 0, minOf(text.length, totalSize - offset))
        return result
    }

    @Test
    fun sniffsCommonImageFormats() {
        assertEquals("image/jpeg", MediaSniffer.sniffMime(bytes(0xFF, 0xD8, 0xFF, 0xE0, 0x00)))
        assertEquals(
            "image/png",
            MediaSniffer.sniffMime(bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00))
        )
        assertEquals("image/gif", MediaSniffer.sniffMime("GIF89a\u0001\u0000".toByteArray(Charsets.ISO_8859_1)))
        assertEquals("image/gif", MediaSniffer.sniffMime("GIF87a\u0001\u0000".toByteArray(Charsets.ISO_8859_1)))
        assertEquals("image/webp", MediaSniffer.sniffMime(withAscii("RIFF".toByteArray(), 8, "WEBP")))
        assertEquals("image/bmp", MediaSniffer.sniffMime(bytes(0x42, 0x4D, 0x36, 0x00)))
        assertEquals("image/tiff", MediaSniffer.sniffMime(bytes(0x49, 0x49, 0x2A, 0x00, 0x08)))
        assertEquals("image/tiff", MediaSniffer.sniffMime(bytes(0x4D, 0x4D, 0x00, 0x2A, 0x00)))
    }

    @Test
    fun sniffsIsoBmffFamilyByBrand() {
        fun ftyp(brand: String): ByteArray {
            val header = ByteArray(40)
            "ftyp".toByteArray().copyInto(header, 4)
            brand.toByteArray(Charsets.ISO_8859_1).copyInto(header, 8)
            return header
        }
        assertEquals("video/mp4", MediaSniffer.sniffMime(ftyp("isom")))
        assertEquals("video/mp4", MediaSniffer.sniffMime(ftyp("mp42")))
        assertEquals("video/mp4", MediaSniffer.sniffMime(ftyp("M4V ")))
        assertEquals("video/quicktime", MediaSniffer.sniffMime(ftyp("qt  ")))
        assertEquals("video/3gpp", MediaSniffer.sniffMime(ftyp("3gp4")))
        assertEquals("video/3gpp", MediaSniffer.sniffMime(ftyp("3g2a")))
        assertEquals("image/heic", MediaSniffer.sniffMime(ftyp("heic")))
        assertEquals("image/heic", MediaSniffer.sniffMime(ftyp("mif1")))
        assertEquals("image/avif", MediaSniffer.sniffMime(ftyp("avif")))
        assertNull(MediaSniffer.sniffMime(ftyp("zzzz")))
    }

    @Test
    fun sniffsMatroskaAndWebm() {
        val mkv = ByteArray(64)
        bytes(0x1A, 0x45, 0xDF, 0xA3).copyInto(mkv, 0)
        "matroska".toByteArray().copyInto(mkv, 20)
        assertEquals("video/x-matroska", MediaSniffer.sniffMime(mkv))

        val webm = ByteArray(64)
        bytes(0x1A, 0x45, 0xDF, 0xA3).copyInto(webm, 0)
        "webm".toByteArray().copyInto(webm, 20)
        assertEquals("video/webm", MediaSniffer.sniffMime(webm))
    }

    @Test
    fun sniffsAvi() {
        assertEquals("video/x-msvideo", MediaSniffer.sniffMime(withAscii("RIFF".toByteArray(), 8, "AVI ")))
    }

    @Test
    fun sniffsOtherVideoFormats() {
        // MPEG-TS: 0x47 sync byte at 0 and 188.
        val ts = ByteArray(376)
        ts[0] = 0x47
        ts[188] = 0x47
        ts[1] = 0x40
        assertEquals("video/mp2t", MediaSniffer.sniffMime(ts))
        // A single sync byte is not enough (avoids false positives on files starting with 'G').
        assertNull(MediaSniffer.sniffMime(bytes(0x47, 0x40, 0x11, 0x10)))
        assertNull(MediaSniffer.sniffMime(bytes(0x47, 0x50, 0x11, 0x10)))

        // MPEG program stream: 00 00 01 BA.
        assertEquals("video/mpeg", MediaSniffer.sniffMime(bytes(0x00, 0x00, 0x01, 0xBA, 0x44)))
        // FLV: "FLV" + version 1.
        assertEquals("video/x-flv", MediaSniffer.sniffMime("FLV\u0001\u0005".toByteArray(Charsets.ISO_8859_1)))
        // ASF / WMV GUID.
        assertEquals(
            "video/x-ms-wmv",
            MediaSniffer.sniffMime(bytes(0x30, 0x26, 0xB2, 0x75, 0x8E, 0x66, 0xCF, 0x11, 0x00))
        )
        // "FLV" with another version byte is not recognized.
        assertNull(MediaSniffer.sniffMime("FLV\u0002\u0005".toByteArray(Charsets.ISO_8859_1)))
    }

    @Test
    fun sniffStreamReadsHeaderAndHandlesShortInput() {
        val jpeg = bytes(0xFF, 0xD8, 0xFF, 0xE0, 0x00)
        assertEquals("image/jpeg", MediaSniffer.sniffStream(ByteArrayInputStream(jpeg)))
        assertNull(MediaSniffer.sniffStream(ByteArrayInputStream(ByteArray(0))))
        assertNull(MediaSniffer.sniffStream(ByteArrayInputStream("plain text".toByteArray())))
        // MPEG-TS needs the sync byte 188 bytes in.
        val ts = ByteArray(400)
        ts[0] = 0x47
        ts[188] = 0x47
        assertEquals("video/mp2t", MediaSniffer.sniffStream(ByteArrayInputStream(ts)))
    }

    @Test
    fun sniffsAudioAndOggFormats() {
        fun ftyp(brand: String): ByteArray {
            val header = ByteArray(40)
            "ftyp".toByteArray().copyInto(header, 4)
            brand.toByteArray(Charsets.ISO_8859_1).copyInto(header, 8)
            return header
        }
        assertEquals("audio/mp4", MediaSniffer.sniffMime(ftyp("M4A ")))
        assertEquals("audio/mp4", MediaSniffer.sniffMime(ftyp("M4B ")))
        assertEquals("audio/mpeg", MediaSniffer.sniffMime("ID3\u0004\u0000".toByteArray(Charsets.ISO_8859_1)))
        assertEquals("audio/mpeg", MediaSniffer.sniffMime(bytes(0xFF, 0xFB, 0x90, 0x00)))
        assertEquals("audio/flac", MediaSniffer.sniffMime("fLaC\u0000".toByteArray(Charsets.ISO_8859_1)))
        assertEquals("audio/amr", MediaSniffer.sniffMime("#!AMR\n".toByteArray(Charsets.ISO_8859_1)))
        assertEquals("audio/wav", MediaSniffer.sniffMime(withAscii("RIFF".toByteArray(), 8, "WAVE")))

        val oggAudio = ByteArray(64)
        "OggS".toByteArray().copyInto(oggAudio, 0)
        "OpusHead".toByteArray().copyInto(oggAudio, 28)
        assertEquals("audio/ogg", MediaSniffer.sniffMime(oggAudio))

        val oggVideo = ByteArray(64)
        "OggS".toByteArray().copyInto(oggVideo, 0)
        "theora".toByteArray().copyInto(oggVideo, 28)
        assertEquals("video/ogg", MediaSniffer.sniffMime(oggVideo))
    }

    @Test
    fun sniffsQuickTimeWithoutFtypAtom() {
        val moov = ByteArray(16)
        "moov".toByteArray().copyInto(moov, 4)
        assertEquals("video/quicktime", MediaSniffer.sniffMime(moov))
        val mdat = ByteArray(16)
        "mdat".toByteArray().copyInto(mdat, 4)
        assertEquals("video/quicktime", MediaSniffer.sniffMime(mdat))
    }

    @Test
    fun extensionsForOtherVideoFormats() {
        assertEquals("clip.ts", MediaSniffer.ensureMediaExtension("clip.bin", "video/mp2t"))
        assertEquals("clip.mpg", MediaSniffer.ensureMediaExtension("clip", "video/mpeg"))
        assertEquals("clip.flv", MediaSniffer.ensureMediaExtension("clip.dat", "video/x-flv"))
        assertEquals("clip.wmv", MediaSniffer.ensureMediaExtension("clip", "video/x-ms-wmv"))
        assertEquals("song.mp3", MediaSniffer.ensureMediaExtension("song.bin", "audio/mpeg"))
        assertEquals("song.m4a", MediaSniffer.ensureMediaExtension("song", "audio/mp4"))
        assertEquals("clip.ogg", MediaSniffer.ensureMediaExtension("clip", "video/ogg"))
    }

    @Test
    fun unknownOrShortHeadersReturnNull() {
        assertNull(MediaSniffer.sniffMime(ByteArray(0)))
        assertNull(MediaSniffer.sniffMime(bytes(0xFF, 0xD8)))
        assertNull(MediaSniffer.sniffMime("hello world, not a media file".toByteArray()))
        assertNull(MediaSniffer.sniffMime(bytes(0x25, 0x50, 0x44, 0x46, 0x2D))) // %PDF-
    }

    @Test
    fun genericMimeDetection() {
        assertTrue(MediaSniffer.isGenericMime(null))
        assertTrue(MediaSniffer.isGenericMime(""))
        assertTrue(MediaSniffer.isGenericMime("application/octet-stream"))
        assertTrue(MediaSniffer.isGenericMime("*/*"))
        assertFalse(MediaSniffer.isGenericMime("image/jpeg"))
        assertFalse(MediaSniffer.isGenericMime("video/mp4"))
        assertFalse(MediaSniffer.isGenericMime("application/pdf"))
    }

    @Test
    fun repairsMissingOrGenericExtensions() {
        assertEquals("photo.jpg", MediaSniffer.ensureMediaExtension("photo.bin", "image/jpeg"))
        assertEquals("photo.jpg", MediaSniffer.ensureMediaExtension("photo", "image/jpeg"))
        assertEquals("photo.jpg", MediaSniffer.ensureMediaExtension("photo.dat", "image/jpeg"))
        assertEquals("photo.png", MediaSniffer.ensureMediaExtension("photo.tmp", "image/png"))
        assertEquals("clip.mp4", MediaSniffer.ensureMediaExtension("clip", "video/mp4"))
        assertEquals("clip.mp4", MediaSniffer.ensureMediaExtension("clip.bin", "video/mp4"))
        assertEquals("IMG.2024.jpg", MediaSniffer.ensureMediaExtension("IMG.2024", "image/jpeg"))
        assertEquals(".hidden.jpg", MediaSniffer.ensureMediaExtension(".hidden", "image/jpeg"))
    }

    @Test
    fun correctExtensionsAndNonMediaNamesAreKept() {
        assertEquals("photo.jpg", MediaSniffer.ensureMediaExtension("photo.jpg", "image/jpeg"))
        assertEquals("IMG_0001.PNG", MediaSniffer.ensureMediaExtension("IMG_0001.PNG", "image/png"))
        assertEquals("video.mkv", MediaSniffer.ensureMediaExtension("video.mkv", "video/x-matroska"))
        assertEquals("document.pdf", MediaSniffer.ensureMediaExtension("document.pdf", "application/pdf"))
        assertEquals("archive.zip", MediaSniffer.ensureMediaExtension("archive.zip", "application/zip"))
        assertEquals("file.bin", MediaSniffer.ensureMediaExtension("file.bin", "application/octet-stream"))
        assertEquals("unknown.xyz", MediaSniffer.ensureMediaExtension("unknown.xyz", "application/x-weird"))
    }
}
