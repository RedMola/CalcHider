package com.redmola.calchider.util

import java.io.InputStream
import java.util.Locale

/**
 * Detects image and video types from file contents (magic bytes) and repairs file extensions.
 * Pure JVM code, unit tested. Useful when moving files out of other media hider apps that
 * rename files to ".bin" or remove the extension.
 */
object MediaSniffer {
    /** Number of leading bytes read before sniffing (enough for MPEG-TS sync and EBML text). */
    const val HEADER_BYTES = 512

    private val GENERIC_MIMES = setOf(
        "application/octet-stream",
        "application/unknown",
        "binary/octet-stream",
        "application/binary",
        "*/*"
    )
    private val GENERIC_EXTENSIONS = setOf("bin", "tmp", "dat", "bak", "enc", "file", "unknown", "nomedia")
    private val HEIC_BRANDS = setOf(
        "heic", "heix", "hevc", "hevx", "heim", "heis", "hevm", "hevs", "mif1", "msf1"
    )
    private val MP4_BRANDS = setOf(
        "M4V", "M4VH", "M4VP", "mp41", "mp42", "mp71", "isom", "iso2", "iso3", "iso4", "iso5", "iso6",
        "avc1", "dash", "mmp4", "msnv", "f4v"
    )

    /** True when the mime type gives no usable information and the content should be sniffed. */
    fun isGenericMime(mimeType: String?): Boolean {
        val mime = mimeType?.trim()?.lowercase(Locale.US) ?: return true
        return mime.isEmpty() || mime in GENERIC_MIMES
    }

    /** Reads the first bytes of [input] and sniffs their type. Does not close the stream. */
    fun sniffStream(input: InputStream): String? {
        val header = ByteArray(HEADER_BYTES)
        var total = 0
        while (total < header.size) {
            val read = input.read(header, total, header.size - total)
            if (read < 0) break
            total += read
        }
        return if (total == 0) null else sniffMime(header.copyOf(total))
    }

    /** Returns an image or video mime type when [header] (first bytes of a file) is recognized. */
    fun sniffMime(header: ByteArray): String? {
        // Audio: MP3 (ID3 tag or frame sync), FLAC, AMR, Ogg (audio or Theora video).
        if (header.size >= 3 && ascii(header, 0, 3) == "ID3") return "audio/mpeg"
        if (header.size >= 2 && u(header, 0) == 0xFF &&
            (u(header, 1) == 0xFB || u(header, 1) == 0xF3 || u(header, 1) == 0xF2 || u(header, 1) == 0xFA)
        ) {
            return "audio/mpeg"
        }
        if (header.size >= 4 && ascii(header, 0, 4) == "fLaC") return "audio/flac"
        if (header.size >= 5 && ascii(header, 0, 5) == "#!AMR") return "audio/amr"
        if (header.size >= 4 && ascii(header, 0, 4) == "OggS") {
            val text = String(header, 0, header.size, Charsets.ISO_8859_1).lowercase(Locale.US)
            return if (text.contains("theora")) "video/ogg" else "audio/ogg"
        }
        if (header.size >= 3 && u(header, 0) == 0xFF && u(header, 1) == 0xD8 && u(header, 2) == 0xFF) {
            return "image/jpeg"
        }
        if (header.size >= 8 &&
            u(header, 0) == 0x89 && ascii(header, 1, 3) == "PNG" &&
            u(header, 4) == 0x0D && u(header, 5) == 0x0A && u(header, 6) == 0x1A && u(header, 7) == 0x0A
        ) {
            return "image/png"
        }
        if (header.size >= 6) {
            val gif = ascii(header, 0, 6)
            if (gif == "GIF87a" || gif == "GIF89a") return "image/gif"
        }
        if (header.size >= 12 && ascii(header, 0, 4) == "RIFF") {
            when (ascii(header, 8, 4)) {
                "WEBP" -> return "image/webp"
                "AVI " -> return "video/x-msvideo"
                "WAVE" -> return "audio/wav"
            }
        }
        if (header.size >= 2 && ascii(header, 0, 2) == "BM") return "image/bmp"
        if (header.size >= 4) {
            val tiff = ascii(header, 0, 4)
            if (tiff == "II*\u0000" || tiff == "MM\u0000*") return "image/tiff"
        }
        if (header.size >= 12 && ascii(header, 4, 4) == "ftyp") {
            val brand = ascii(header, 8, 4).trim()
            return when {
                brand == "M4A" || brand == "M4B" -> "audio/mp4"
                brand.startsWith("avif") || brand.startsWith("avis") -> "image/avif"
                brand in HEIC_BRANDS -> "image/heic"
                brand == "qt" -> "video/quicktime"
                brand.startsWith("3gp") || brand.startsWith("3g2") -> "video/3gpp"
                brand in MP4_BRANDS || brand.startsWith("mp4") || brand.startsWith("iso") || brand.startsWith("M4") -> "video/mp4"
                else -> null
            }
        }
        if (header.size >= 4 &&
            u(header, 0) == 0x1A && u(header, 1) == 0x45 && u(header, 2) == 0xDF && u(header, 3) == 0xA3
        ) {
            // Matroska / WebM (EBML header). The DocType string appears near the start.
            val text = String(header, 0, header.size, Charsets.ISO_8859_1).lowercase(Locale.US)
            return if (text.contains("webm")) "video/webm" else "video/x-matroska"
        }
        // MPEG transport stream: 0x47 sync bytes 188 bytes apart.
        if (header.size > 188 && u(header, 0) == 0x47 && u(header, 188) == 0x47) {
            return "video/mp2t"
        }
        // MPEG program stream: pack start code 00 00 01 BA.
        if (header.size >= 4 &&
            u(header, 0) == 0x00 && u(header, 1) == 0x00 && u(header, 2) == 0x01 && u(header, 3) == 0xBA
        ) {
            return "video/mpeg"
        }
        // FLV: "FLV" + version byte (1).
        if (header.size >= 4 && ascii(header, 0, 3) == "FLV" && u(header, 3) == 0x01) {
            return "video/x-flv"
        }
        // ASF / WMV GUID: 30 26 B2 75 8E 66 CF 11.
        if (header.size >= 8 &&
            u(header, 0) == 0x30 && u(header, 1) == 0x26 && u(header, 2) == 0xB2 && u(header, 3) == 0x75 &&
            u(header, 4) == 0x8E && u(header, 5) == 0x66 && u(header, 6) == 0xCF && u(header, 7) == 0x11
        ) {
            return "video/x-ms-wmv"
        }
        // Older QuickTime files without an ftyp atom start with moov/mdat/wide at offset 4.
        if (header.size >= 8) {
            val atom = ascii(header, 4, 4)
            if (atom == "moov" || atom == "mdat" || atom == "wide") return "video/quicktime"
        }
        return null
    }

    fun extensionFor(mimeType: String): String? = when (mimeType.lowercase(Locale.US)) {
        "image/jpeg" -> "jpg"
        "image/png" -> "png"
        "image/gif" -> "gif"
        "image/webp" -> "webp"
        "image/bmp" -> "bmp"
        "image/heic", "image/heif" -> "heic"
        "image/avif" -> "avif"
        "image/tiff" -> "tif"
        "video/mp4", "video/m4v" -> "mp4"
        "video/x-matroska" -> "mkv"
        "video/webm" -> "webm"
        "video/3gpp", "video/3gpp2" -> "3gp"
        "video/quicktime" -> "mov"
        "video/x-msvideo" -> "avi"
        "video/mp2t" -> "ts"
        "video/mpeg" -> "mpg"
        "video/x-flv" -> "flv"
        "video/x-ms-wmv", "video/x-ms-asf" -> "wmv"
        "video/ogg" -> "ogg"
        "audio/mpeg" -> "mp3"
        "audio/mp4" -> "m4a"
        "audio/ogg" -> "ogg"
        "audio/flac" -> "flac"
        "audio/wav" -> "wav"
        "audio/amr" -> "amr"
        else -> null
    }

    /**
     * Gives image/video files a usable extension when the name has none or only a generic one
     * (for example ".bin" or ".dat"). Names that already look right are left unchanged.
     */
    fun ensureMediaExtension(name: String, mimeType: String): String {
        val mime = mimeType.lowercase(Locale.US)
        if (!mime.startsWith("image/") && !mime.startsWith("video/") && !mime.startsWith("audio/")) return name
        val dot = name.lastIndexOf('.')
        // A leading dot (e.g. ".hidden") is part of the name, not an extension.
        val hasExtension = dot > 0 && dot < name.length - 1
        val ext = if (hasExtension) name.substring(dot + 1).lowercase(Locale.US) else ""
        val looksValid = ext.length in 1..8 &&
            ext.all { it.isLetterOrDigit() } &&
            ext.any { it.isLetter() } &&
            ext !in GENERIC_EXTENSIONS
        if (looksValid) return name
        val proper = extensionFor(mime) ?: return name
        // Replace cleanly-known generic extensions (".bin", ".dat"...); otherwise just append.
        return when {
            dot > 0 && ext in GENERIC_EXTENSIONS -> "${name.substring(0, dot)}.$proper"
            else -> "$name.$proper"
        }
    }

    private fun u(bytes: ByteArray, index: Int): Int = bytes[index].toInt() and 0xFF

    private fun ascii(bytes: ByteArray, offset: Int, length: Int): String =
        String(bytes, offset, length, Charsets.ISO_8859_1)
}
