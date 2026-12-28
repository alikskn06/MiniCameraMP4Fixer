package com.albus.minicameramp4fixer.core

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import java.io.File
import java.util.Locale

/**
 * FFprobe yokken kaynak dosyayı okumak için yedek yol:
 *  - MediaMetadataRetriever: süre, boyut, döndürme, temel etiketler (tarih, kamera, sanatçı, konum)
 *  - MediaExtractor: iz codec MIME'ları, fps, renk aralığı, ses kanal/örnekleme bilgisi
 *  - RiffReader: AVI kaynaklar için MJPEG/PCM/full-range ve LIST/INFO etiketleri
 */
object DeviceMediaProbe {

    fun probe(context: Context, uri: Uri, filePath: String?, displayName: String = ""): MediaInfo {
        var durationMs = 0L
        var width = 0
        var height = 0
        var rotation = 0
        var fps = 0.0
        var hasAudio = false
        var videoCodec = ""
        var audioCodec = ""
        var channels = 0
        var sampleRate = 0
        var colorRange = ""
        var colorSpace = ""
        var pixFmt = ""
        var videoBitrate = 0L
        val tags = linkedMapOf<String, String>()

        // 1) MediaMetadataRetriever
        val retriever = MediaMetadataRetriever()
        try {
            if (filePath != null) retriever.setDataSource(filePath) else retriever.setDataSource(context, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.let { durationMs = it }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()?.let { width = it }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()?.let { height = it }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull()?.let { rotation = it }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)?.let {
                hasAudio = it.equals("yes", ignoreCase = true)
            }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()?.let { videoBitrate = it }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toDoubleOrNull()?.let { fps = it }
            putTag(tags, "date", retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE))
            putTag(tags, "make", null)
            putTag(tags, "model", null)
            val artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_AUTHOR)
            putTag(tags, "artist", artist)
            try {
                putTag(tags, "location", retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION))
            } catch (_: Throwable) {
                // eski cihazlarda konum anahtarı olmayabilir
            }
        } catch (_: Throwable) {
            // retriever başarısız olsa da diğer yollar denenir
        } finally {
            try {
                retriever.release()
            } catch (_: Throwable) {
                // yoksay
            }
        }

        // 2) MediaExtractor (iz MIME -> codec, fps, ses bilgisi, renk aralığı)
        val extractor = MediaExtractor()
        try {
            if (filePath != null) extractor.setDataSource(filePath) else extractor.setDataSource(context, uri, null)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME)?.lowercase(Locale.US) ?: continue
                if (mime.startsWith("video/") && videoCodec.isEmpty()) {
                    videoCodec = mapMimeToCodec(mime)
                    if (width <= 0) width = format.optInt(MediaFormat.KEY_WIDTH)
                    if (height <= 0) height = format.optInt(MediaFormat.KEY_HEIGHT)
                    val frameRate = format.optDouble(MediaFormat.KEY_FRAME_RATE)
                    if (fps <= 0.0 && frameRate > 0.0 && frameRate < 240.0) fps = frameRate
                    if (colorRange.isEmpty()) {
                        val range = format.optInt(MediaFormat.KEY_COLOR_RANGE)
                        colorRange = when (range) {
                            MediaFormat.COLOR_RANGE_FULL -> "pc"
                            MediaFormat.COLOR_RANGE_LIMITED -> "tv"
                            else -> colorRange
                        }
                    }
                    if (colorSpace.isEmpty()) colorSpace = formatColorSpace(format)
                } else if (mime.startsWith("audio/") && audioCodec.isEmpty()) {
                    hasAudio = true
                    audioCodec = mapMimeToCodec(mime)
                    channels = format.optInt(MediaFormat.KEY_CHANNEL_COUNT)
                    sampleRate = format.optInt(MediaFormat.KEY_SAMPLE_RATE)
                }
            }
        } catch (_: Throwable) {
            // yoksay
        } finally {
            try {
                extractor.release()
            } catch (_: Throwable) {
                // yoksay
            }
        }

        // 3) RIFF/AVI okuyucu: content:// URI doğrudan InputStream ile okunur (cache'e kopyalanmaz)
        val looksAvi = (filePath ?: displayName).lowercase(Locale.US).let { it.endsWith(".avi") || it.endsWith(".riff") }
        if (looksAvi) {
            val riff: RiffInfo? = if (filePath != null) {
                RiffReader.read(filePath)
            } else {
                try {
                    context.contentResolver.openInputStream(uri)?.use { input -> RiffReader.readStream(input) }
                } catch (_: Throwable) {
                    null
                }
            }
            riff?.let { info ->
                if (info.videoCodec.isNotBlank()) videoCodec = info.videoCodec
                if (info.pixFmt.isNotBlank()) pixFmt = info.pixFmt
                if (info.colorRange.isNotBlank()) colorRange = info.colorRange
                if (info.width > 0 && width <= 0) width = info.width
                if (info.height > 0 && height <= 0) height = info.height
                if (info.fps > 0.0 && fps <= 0.0) fps = info.fps
                if (durationMs <= 0L) durationMs = info.durationMs
                if (info.audioCodec.isNotBlank()) {
                    audioCodec = info.audioCodec
                    hasAudio = true
                }
                if (info.channels > 0) channels = info.channels
                if (info.sampleRate > 0) sampleRate = info.sampleRate
                info.tags.forEach { (k, v) -> if (v.isNotBlank() && !tags.containsKey(k)) tags[k] = v }
            }
        }

        val sizeBytes = filePath?.let { File(it).length() } ?: run {
            try {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: 0L
            } catch (_: Throwable) {
                0L
            }
        }

        return MediaInfo(
            durationMs = durationMs,
            fps = fps,
            videoCodec = videoCodec,
            width = width,
            height = height,
            pixFmt = pixFmt,
            colorRange = colorRange,
            colorSpace = colorSpace,
            videoBitrate = videoBitrate,
            hasAudio = hasAudio,
            audioCodec = audioCodec,
            channels = channels,
            sampleRate = sampleRate,
            sizeBytes = sizeBytes,
            rotationTag = rotation,
            formatTags = tags
        )
    }

    /** MediaFormat renk uzayını FFmpeg color_space adına çevirir (API 29+); bilinmiyorsa boş. */
    private fun formatColorSpace(format: MediaFormat): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return ""
        if (!format.containsKey(MediaFormat.KEY_COLOR_STANDARD)) return ""
        return try {
            when (format.getInteger(MediaFormat.KEY_COLOR_STANDARD)) {
                MediaFormat.COLOR_STANDARD_BT709 -> "bt709"
                MediaFormat.COLOR_STANDARD_BT601_PAL -> "bt470bg"
                MediaFormat.COLOR_STANDARD_BT601_NTSC -> "smpte170m"
                else -> ""
            }
        } catch (_: Throwable) {
            ""
        }
    }

    private fun putTag(tags: MutableMap<String, String>, key: String, value: String?) {
        val v = value?.trim()
        if (!v.isNullOrEmpty() && !tags.containsKey(key)) tags[key] = v
    }

    private fun mapMimeToCodec(mime: String): String = when (mime) {
        "video/avc", "video/h264" -> "h264"
        "video/hevc", "video/h265" -> "hevc"
        "video/mp4v-es" -> "mpeg4"
        "video/mpeg2" -> "mpeg2video"
        "video/x-vnd.on2.vp8" -> "vp8"
        "video/x-vnd.on2.vp9" -> "vp9"
        "video/3gpp" -> "h263"
        "video/mjpeg" -> "mjpeg"
        "video/x-ms-wmv" -> "wmv3"
        "audio/mp4a-latm" -> "aac"
        "audio/mpeg" -> "mp3"
        "audio/mpeg-l1", "audio/mpeg-l2" -> "mp2"
        "audio/raw" -> "pcm_s16le"
        "audio/ac3" -> "ac3"
        "audio/eac3" -> "eac3"
        "audio/amr-wb" -> "amr_wb"
        "audio/3gpp" -> "amr_nb"
        "audio/opus" -> "opus"
        "audio/flac" -> "flac"
        "audio/vorbis" -> "vorbis"
        else -> mime.substringAfter('/').replace('-', '_')
    }

    private fun MediaFormat.optInt(key: String): Int = try {
        if (!containsKey(key)) {
            0
        } else {
            try {
                getInteger(key)
            } catch (_: Throwable) {
                getFloat(key).toInt()
            }
        }
    } catch (_: Throwable) {
        0
    }

    private fun MediaFormat.optDouble(key: String): Double = try {
        if (!containsKey(key)) {
            0.0
        } else {
            try {
                getFloat(key).toDouble()
            } catch (_: Throwable) {
                getInteger(key).toDouble()
            }
        }
    } catch (_: Throwable) {
        0.0
    }
}
