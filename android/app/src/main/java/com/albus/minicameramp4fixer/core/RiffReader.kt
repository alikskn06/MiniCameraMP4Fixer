package com.albus.minicameramp4fixer.core

import java.io.BufferedInputStream
import java.io.FileInputStream
import java.io.InputStream

data class RiffInfo(
    val tags: Map<String, String> = emptyMap(),
    val videoFourcc: String = "",
    val videoCodec: String = "",
    val pixFmt: String = "",
    val colorRange: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val fps: Double = 0.0,
    val durationMs: Long = 0L,
    val audioFormatTag: Int = 0,
    val audioCodec: String = "",
    val channels: Int = 0,
    val sampleRate: Int = 0
)

/**
 * ExifTool olmadan AVI/RIFF dosyalarından güvenli, sınırlı bir okuma yapar:
 * LIST/INFO etiketleri (INAM, IART, ICMT, ICRD, ISFT, ISBJ ...), üst düzey idit/IDIT,
 * strh/strf ile video fourcc + boyut + fps, ses format etiketi + kanal + örnekleme hızı.
 * exif/olym gibi bilinmeyen LIST blokları atlanır; bozuk dosyalarda sessizce null döner.
 */
object RiffReader {
    private const val MAX_DEPTH = 6
    private const val MAX_INFO_CHUNK = 1 shl 20
    private const val MAX_STRH_BYTES = 48
    private const val MAX_STRF_BYTES = 80
    private const val MAX_INFO_VALUE_BYTES = 512

    /** Dosya yolundan okur (FFmpeg girdisi gibi yerel dosyalar için). */
    fun read(path: String): RiffInfo? = try {
        FileInputStream(path).use { readStream(it) }
    } catch (_: Throwable) {
        null
    }

    /**
     * Açık bir akıştan (ör. content:// URI InputStream) doğrudan okur; dosya cache'e kopyalanmaz.
     * Yalnızca başlık / LIST INFO / IDIT / strh / strf parçaları okunur, "movi" verisi gelince durur.
     */
    fun readStream(input: InputStream): RiffInfo? {
        return try {
            val cursor = StreamCursor(BufferedInputStream(input, 64 * 1024))
            val header = cursor.readFully(12) ?: return null
            if (String(header, 0, 4, Charsets.US_ASCII) != "RIFF") return null
            if (String(header, 8, 4, Charsets.US_ASCII) != "AVI ") return null
            val riffSize = leInt(header, 4).toLong() and 0xFFFFFFFFL
            val end = if (riffSize > 0L) 8L + riffSize else Long.MAX_VALUE
            val state = ParseState()
            parseChunks(cursor, end, 0, state)
            state.toInfo()
        } catch (_: Throwable) {
            null
        }
    }

    /** Sıralı akış üzerinde konum takibi yapan okuyucu. */
    private class StreamCursor(private val input: InputStream) {
        var pos: Long = 0L
            private set

        fun readFully(n: Int): ByteArray? {
            if (n <= 0) return ByteArray(0)
            val data = ByteArray(n)
            var off = 0
            while (off < n) {
                val read = input.read(data, off, n - off)
                if (read < 0) return null
                off += read
                pos += read
            }
            return data
        }

        /** n bayta kadar okur; akış biterse okunabilen kısmı döner. */
        fun readUpTo(n: Int): ByteArray? {
            if (n <= 0) return ByteArray(0)
            val data = ByteArray(n)
            var off = 0
            while (off < n) {
                val read = input.read(data, off, n - off)
                if (read < 0) break
                off += read
                pos += read
            }
            return when {
                off == 0 -> null
                off == n -> data
                else -> data.copyOf(off)
            }
        }

        fun skip(n: Long): Boolean {
            if (n <= 0) return true
            var remaining = n
            val buf = ByteArray(8 * 1024)
            while (remaining > 0) {
                val step = minOf(remaining, buf.size.toLong()).toInt()
                val read = input.read(buf, 0, step)
                if (read < 0) return false
                remaining -= read
                pos += read
            }
            return true
        }

        fun seekTo(target: Long): Boolean {
            if (target < pos) return false
            return skip(target - pos)
        }
    }

    private class ParseState {
        val tags = linkedMapOf<String, String>()
        var streamType: String = ""
        var videoFourcc: String = ""
        var width = 0
        var height = 0
        var fps = 0.0
        var durationMs = 0L
        var audioFormatTag = 0
        var channels = 0
        var sampleRate = 0

        fun toInfo(): RiffInfo {
            val (codec, pixFmt, range) = mapVideo(videoFourcc)
            val audioCodec = mapAudio(audioFormatTag)
            return RiffInfo(
                tags = tags.toMap(),
                videoFourcc = videoFourcc,
                videoCodec = codec,
                pixFmt = pixFmt,
                colorRange = range,
                width = width,
                height = height,
                fps = fps,
                durationMs = durationMs,
                audioFormatTag = audioFormatTag,
                audioCodec = audioCodec,
                channels = channels,
                sampleRate = sampleRate
            )
        }
    }

    private fun parseChunks(cursor: StreamCursor, end: Long, depth: Int, state: ParseState) {
        if (depth > MAX_DEPTH) return
        while (cursor.pos + 8 <= end) {
            val head = cursor.readFully(8) ?: return
            val id = String(head, 0, 4, Charsets.US_ASCII)
            val size = leInt(head, 4).toLong() and 0xFFFFFFFFL
            val dataStart = cursor.pos
            val dataEnd = if (size > end - dataStart) end else dataStart + size
            when (id) {
                "LIST" -> {
                    if (size >= 4) {
                        val typeBytes = cursor.readFully(4) ?: return
                        val listType = String(typeBytes, 0, 4, Charsets.US_ASCII)
                        when (listType) {
                            "INFO" -> readInfoList(cursor, dataEnd, state)
                            "hdrl", "strl", "odml", "AVIX" -> {
                                if (listType == "strl") state.streamType = ""
                                parseChunks(cursor, dataEnd, depth + 1, state)
                            }
                            "movi" -> return // medya verisi: taramayı bitir
                            else -> Unit // exif / olym / bilinmeyen listeler güvenle atlanır
                        }
                    }
                }
                "idit", "IDIT" -> {
                    val len = minOf((dataEnd - dataStart).coerceAtLeast(0L), MAX_INFO_CHUNK.toLong()).toInt()
                    if (len > 0) cursor.readUpTo(len)?.let { bytes -> asciiOf(bytes)?.let { state.tags["date"] = it } }
                }
                "strh" -> {
                    val len = minOf((dataEnd - dataStart).coerceAtLeast(0L), MAX_STRH_BYTES.toLong()).toInt()
                    if (len > 0) cursor.readUpTo(len)?.let { parseStreamHeader(it, state) }
                }
                "strf" -> {
                    val len = minOf((dataEnd - dataStart).coerceAtLeast(0L), MAX_STRF_BYTES.toLong()).toInt()
                    if (len > 0) cursor.readUpTo(len)?.let { parseStreamFormat(it, state) }
                }
                "movi", "idx1" -> return // kalan devasa medya verisini okuma
            }
            val next = dataStart + size + (size and 1L)
            if (!cursor.seekTo(next)) return
        }
    }

    private fun readInfoList(cursor: StreamCursor, end: Long, state: ParseState) {
        while (cursor.pos + 8 <= end) {
            val head = cursor.readFully(8) ?: return
            val id = String(head, 0, 4, Charsets.US_ASCII)
            val size = leInt(head, 4).toLong() and 0xFFFFFFFFL
            val dataStart = cursor.pos
            val dataEnd = if (size > end - dataStart) end else dataStart + size
            val key = infoKeyFor(id)
            val readLen = minOf((dataEnd - dataStart).coerceAtLeast(0L), MAX_INFO_VALUE_BYTES.toLong()).toInt()
            if (key != null && readLen > 0) {
                cursor.readUpTo(readLen)?.let { bytes ->
                    asciiOf(bytes)?.let { value -> if (value.isNotBlank()) state.tags[key] = value }
                }
            }
            val next = dataStart + size + (size and 1L)
            if (!cursor.seekTo(next)) return
        }
    }

    private fun infoKeyFor(id: String): String? = when (id.uppercase()) {
        "INAM" -> "title"
        "IART" -> "artist"
        "ICMT" -> "comment"
        "ICRD" -> "date"
        "IDIT" -> "date"
        "ISFT" -> "software"
        "ISBJ" -> "description"
        "ICOP" -> "copyright"
        "IGNR" -> "genre"
        "IPRD" -> "product"
        "ILNG" -> "language"
        "IKEY" -> "keywords"
        "IARL" -> "location"
        else -> null
    }

    private fun parseStreamHeader(data: ByteArray, state: ParseState) {
        if (data.size < 48) return
        state.streamType = String(data, 0, 4, Charsets.US_ASCII).trim().lowercase()
        if (state.streamType == "vids") {
            val handler = String(data, 4, 4, Charsets.US_ASCII).trim()
            if (handler.isNotEmpty() && handler.all { it.code in 32..126 }) state.videoFourcc = handler
            val scale = leInt(data, 20)
            val rate = leInt(data, 24)
            if (scale > 0 && rate > 0) {
                val fps = rate.toDouble() / scale.toDouble()
                if (fps in 1.0..240.0) {
                    state.fps = fps
                    val frames = leInt(data, 32).toLong() and 0xFFFFFFFFL
                    state.durationMs = (frames * 1000.0 / fps).toLong()
                }
            }
        }
    }

    private fun parseStreamFormat(data: ByteArray, state: ParseState) {
        // PCM ses başlığı (WAVEFORMAT) 16 bayttır; mini kameralar bu kısa biçimi yazar.
        if (data.size < 16) return
        if (state.streamType == "vids") {
            if (data.size < 20) return
            val w = leInt(data, 4)
            val h = leInt(data, 8)
            if (w > 0 && h > 0) {
                state.width = w
                state.height = kotlin.math.abs(h)
            }
            val compression = String(data, 16, 4, Charsets.US_ASCII).trim()
            if (compression.isNotEmpty() && compression.all { it.code in 32..126 }) {
                state.videoFourcc = compression
            } else if (state.videoFourcc.isEmpty()) {
                state.videoFourcc = "raw"
            }
        } else if (state.streamType == "auds") {
            val tag = leShort(data, 0)
            val ch = leShort(data, 2)
            val rate = leInt(data, 4)
            if (tag > 0) state.audioFormatTag = tag
            if (ch > 0) state.channels = ch
            if (rate > 0) state.sampleRate = rate
        }
    }

    private fun asciiOf(bytes: ByteArray): String? {
        var cut = 0
        while (cut < bytes.size && bytes[cut].toInt() != 0) cut++
        return String(bytes, 0, cut, Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
    }

    private fun leInt(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun leShort(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)
}

private fun mapVideo(fourcc: String): Triple<String, String, String> {
        return when (fourcc.uppercase()) {
            "MJPG", "MJPA", "JPEG", "DMB1" -> Triple("mjpeg", "yuvj420p", "pc")
            "H264", "X264", "AVC1", "DAVC" -> Triple("h264", "yuv420p", "tv")
            "HEVC", "H265", "HVC1" -> Triple("hevc", "yuv420p", "tv")
            "XVID", "DIVX", "DX50", "FMP4", "MP4V", "3IV2", "DIV3" -> Triple("mpeg4", "yuv420p", "tv")
            "WMV1", "WMV2", "WMV3", "WVC1" -> Triple("wmv3", "yuv420p", "tv")
            "MPG1", "MPG2" -> Triple("mpeg2video", "yuv420p", "tv")
            "VP80" -> Triple("vp8", "yuv420p", "tv")
            "VP90" -> Triple("vp9", "yuv420p", "tv")
            "YUY2", "UYVY" -> Triple("rawvideo", "yuyv422", "tv")
            "RGB ", "RGB24" -> Triple("rawvideo", "rgb24", "pc")
            else -> Triple(fourcc.lowercase(), "", "")
        }
    }

    private fun mapAudio(tag: Int): String = when (tag) {
        0 -> ""
        1 -> "pcm_s16le"
        2 -> "adpcm_ms"
        0x11 -> "adpcm_ima_wav"
        0x50 -> "mp2"
        0x55 -> "mp3"
        0xFF, 0x1600, 0x1601, 0x1602 -> "aac"
        0x2000 -> "ac3"
        0x2001 -> "dts"
        else -> "tag_0x${tag.toString(16)}"
    }
