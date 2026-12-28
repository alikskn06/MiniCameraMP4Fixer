package com.albus.minicameramp4fixer.core

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Çözümlenmiş tarih: yerel duvar saati + kaynağı (gömülü mü, dosya mı). */
data class ResolvedDate(val local: LocalDateTime, val fromEmbedded: Boolean)

/** Doğrulama uyarıları (metinler servis tarafından string kaynaklarından üretilir). */
sealed class VerifyIssue {
    object NoVideo : VerifyIssue()
    object NoAudio : VerifyIssue()
    object EmptySize : VerifyIssue()
    data class Duration(val sourceMs: Long, val outputMs: Long) : VerifyIssue()
    data class Codec(val expected: String, val found: String) : VerifyIssue()
    data class PixFmt(val expected: String, val found: String) : VerifyIssue()
    data class ColorRange(val expected: String, val found: String) : VerifyIssue()
    data class SampleRate(val expected: Int, val found: Int) : VerifyIssue()
    object DateMissing : VerifyIssue()
}

/**
 * Tarih, metadata ve doğrulama yardımcıları (ExifTool yerine FFprobe + RIFF/MediaMetadataRetriever).
 */
object MetadataHelper {
    private val displayDateFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")
    private val utcFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'", Locale.US)
    private val localFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
    private val dateOnlyFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)

    private val plainDateTimePatterns: List<DateTimeFormatter> = listOf(
        "yyyy-MM-dd'T'HH:mm:ss",
        "yyyy-MM-dd HH:mm:ss",
        "yyyy:MM:dd HH:mm:ss",
        "yyyy/MM/dd HH:mm:ss",
        "yyyy-MM-dd'T'HH:mm:ss.SSS",
        "yyyy-MM-dd'T'HH:mm",
        "yyyy:MM:dd HH:mm",
        "yyyy-MM-dd HH:mm"
    ).map { DateTimeFormatter.ofPattern(it, Locale.US) }

    private val offsetDatePatterns: List<DateTimeFormatter> = listOf(
        "yyyy:MM:dd HH:mm:ssZ",
        "yyyy-MM-dd HH:mm:ssZ",
        "yyyy-MM-dd'T'HH:mm:ssZ"
    ).map { DateTimeFormatter.ofPattern(it, Locale.US) }

    private val DATE_TAG_KEYS = listOf(
        "creation_time", "com.apple.quicktime.creationdate", "date", "date_time_original",
        "exif:datetimeoriginal", "datetimeoriginal", "creationdate", "datecreated"
    )

    /**
     * Sahte fabrika tarihi kontrolü: yıl < 2018 VEYA 2010-06-29 00:00:00 -> true.
     * null tarih de kullanılamaz kabul edilir.
     */
    fun isBogusCameraDate(dateTime: LocalDateTime?): Boolean {
        if (dateTime == null) return true
        if (dateTime.year < 2018) return true
        if (dateTime.year == 2010 && dateTime.monthValue == 6 && dateTime.dayOfMonth == 29 &&
            dateTime.hour == 0 && dateTime.minute == 0 && dateTime.second == 0
        ) {
            return true
        }
        return false
    }

    /** Gömülü tarih metnini ayrıştırır; ofset varsa seçili saat dilimine çevirir, yoksa duvar saati kabul eder. */
    fun parseEmbeddedDate(raw: String?, zone: ZoneId): LocalDateTime? {
        val text = raw?.replace("\u0000", "")?.trim()
        if (text.isNullOrEmpty()) return null
        try {
            return OffsetDateTime.parse(text, DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                .atZoneSameInstant(zone).toLocalDateTime()
        } catch (_: Exception) {
            // sonraki desenler denenir
        }
        for (formatter in offsetDatePatterns) {
            try {
                return OffsetDateTime.parse(text, formatter).atZoneSameInstant(zone).toLocalDateTime()
            } catch (_: Exception) {
                // devam
            }
        }
        for (formatter in plainDateTimePatterns) {
            try {
                return LocalDateTime.parse(text, formatter)
            } catch (_: Exception) {
                // devam
            }
        }
        try {
            return LocalDate.parse(text, dateOnlyFormatter).atStartOfDay()
        } catch (_: Exception) {
            return null
        }
    }

    /**
     * Tarih kaynağına göre kullanılacak tarihi seçer.
     * smart: geçerli gömülü tarih -> gömülü; sahte/eksikse (writeFileDateIfMissing açıksa) dosya tarihi.
     * file: her zaman dosya tarihi. embedded: her zaman gömülü (yoksa dosya tarihi).
     * manual: [manualDate] (elle girilen tarih); yoksa null.
     * [offsetHours] sıfır değilse seçilen tarihe ± saat eklenir (toplu tarih kaydırma).
     */
    fun resolveDate(
        dateSource: String,
        embedded: LocalDateTime?,
        fileDate: LocalDateTime?,
        writeFileDateIfMissing: Boolean,
        manualDate: LocalDateTime? = null,
        offsetHours: Long = 0L
    ): ResolvedDate? {
        val base: ResolvedDate? = when (dateSource) {
            ConversionSettings.DATE_MANUAL -> manualDate?.let { ResolvedDate(it, false) }
            ConversionSettings.DATE_FILE -> fileDate?.let { ResolvedDate(it, false) }
            ConversionSettings.DATE_EMBEDDED -> when {
                embedded != null -> ResolvedDate(embedded, true)
                writeFileDateIfMissing && fileDate != null -> ResolvedDate(fileDate, false)
                else -> null
            }
            else -> when {
                embedded != null && !isBogusCameraDate(embedded) -> ResolvedDate(embedded, true)
                writeFileDateIfMissing && fileDate != null -> ResolvedDate(fileDate, false)
                else -> null
            }
        }
        val resolved = base ?: return null
        val hours = ConversionSettings.normalizeOffsetHours(offsetHours)
        return if (hours == 0L) resolved else resolved.copy(local = resolved.local.plusHours(hours))
    }

    /** Elle girilen tarih (millis) ayarlardaki saat dilimine göre LocalDateTime'a çevrilir. */
    fun manualDateFor(settings: ConversionSettings, zone: ZoneId): LocalDateTime? {
        val millis = settings.manualDateMillis ?: return null
        if (millis <= 0L) return null
        return try {
            LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(millis), zone)
        } catch (_: Exception) {
            null
        }
    }

    /** Ayarlardaki tarih kaynağı + elle tarih + saat kaydırmayı tek çağrıda uygular. */
    fun resolveDateForSettings(
        settings: ConversionSettings,
        embedded: LocalDateTime?,
        fileDate: LocalDateTime?,
        zone: ZoneId
    ): ResolvedDate? = resolveDate(
        dateSource = settings.dateSource,
        embedded = embedded,
        fileDate = fileDate,
        writeFileDateIfMissing = settings.writeFileDateIfMissing,
        manualDate = manualDateFor(settings, zone),
        offsetHours = settings.dateOffsetHours
    )

    /** Yerel duvar saatini seçili saat dilimine göre ISO-8601 ofsetli biçime çevirir (ör. +03:00). */
    fun formatWithOffset(zoned: ZonedDateTime): String {
        val base = zoned.toLocalDateTime().format(localFormatter)
        val offset = zoned.offset
        val offsetText = if (offset.totalSeconds == 0) "+00:00" else offset.id
        return base + offsetText
    }

    /**
     * FFmpeg -metadata çiftlerini üretir:
     *  - Google Fotoğraflar düzeltmesi açık: creation_time UTC (...Z), apple tarihi yerel ofsetli.
     *  - Kapalı: creation_time yerel ofsetli yazılır.
     *  - "date": çözülen tarih geçerliyse yyyy-MM-dd; geçerli tarih yoksa ve gömülü "date"
     *    sahte fabrika tarihiyse (2010-06-29) boş değerle yazılıp format etiketi temizlenir.
     *  - copyMetadata açıksa make/model/artist/copyright/ISRC/comment/description/location aktarılır.
     */
    fun buildMetadataTags(
        settings: ConversionSettings,
        resolved: ResolvedDate?,
        sourceTags: Map<String, String>
    ): Map<String, String> {
        val out = linkedMapOf<String, String>()
        val zone = ConversionSettings.zoneIdFor(settings.timezone)
        if (resolved != null) {
            val zoned = resolved.local.atZone(zone)
            if (settings.googlePhotosTzFix) {
                out["creation_time"] = zoned.withZoneSameInstant(ZoneOffset.UTC).format(utcFormatter)
            } else {
                out["creation_time"] = formatWithOffset(zoned)
            }
            out["com.apple.quicktime.creationdate"] = formatWithOffset(zoned)
            out["date"] = resolved.local.format(dateOnlyFormatter)
        } else {
            // Tarih çözülemedi: gömülü "date" sahte fabrika tarihiyse (2010-06-29) etiketi boşalt.
            val embeddedText = findEmbeddedDateText(sourceTags)
            if (embeddedText != null) {
                val embedded = parseEmbeddedDate(embeddedText, zone)
                if (isBogusCameraDate(embedded)) out["date"] = ""
            }
        }
        if (settings.copyMetadata) {
            pickTag(sourceTags, "make")?.let { out["make"] = it }
            pickTag(sourceTags, "model")?.let { out["model"] = it }
            pickTag(sourceTags, "artist")?.let { out["artist"] = it }
            pickTag(sourceTags, "copyright")?.let { out["copyright"] = it }
            pickTag(sourceTags, "isrc")?.let { out["isrc"] = it }
            pickTag(sourceTags, "comment")?.let { out["comment"] = it }
            pickTag(sourceTags, "description")?.let { out["description"] = it }
            pickTag(sourceTags, "location")?.let { out["location"] = it }
        }
        return out
    }

    /** Anahtar eşleşmesi büyük/küçük harf duyarsız; "exif:make" gibi önekler de denenir. */
    fun pickTag(tags: Map<String, String>, key: String): String? {
        val target = key.lowercase(Locale.US)
        tags.forEach { (k, v) ->
            val lk = k.lowercase(Locale.US)
            if ((lk == target || lk.endsWith(":$target")) && v.isNotBlank()) return v.trim()
        }
        return null
    }

    /** Kaynak etiketlerinden gömülü tarih metnini bulur. */
    fun findEmbeddedDateText(tags: Map<String, String>): String? {
        for (key in DATE_TAG_KEYS) {
            pickTag(tags, key)?.let { return it }
        }
        return null
    }

    fun formatDate(date: LocalDateTime?): String? = date?.format(displayDateFormatter)

    fun formatDuration(ms: Long): String {
        if (ms <= 0) return "0:00"
        val totalSeconds = ms / 1000
        val h = totalSeconds / 3600
        val m = (totalSeconds % 3600) / 60
        val s = totalSeconds % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%d:%02d", m, s)
    }

    /** Teknik rozetler için kısa codec adı (PCM, MJPEG, H.264, ...). */
    fun shortCodecName(codec: String): String {
        val c = codec.lowercase(Locale.US)
        return when {
            c.isEmpty() -> ""
            c.startsWith("pcm") -> "PCM"
            c.startsWith("adpcm") -> "ADPCM"
            c.startsWith("mjpeg") -> "MJPEG"
            c == "h264" || c == "avc1" -> "H.264"
            c == "hevc" || c == "h265" -> "HEVC"
            c == "mpeg4" -> "MPEG4"
            c == "mpeg2video" -> "MPEG2"
            c == "mp3" -> "MP3"
            c == "aac" -> "AAC"
            c == "ac3" -> "AC3"
            c == "rawvideo" -> "RAW"
            else -> codec.take(10).uppercase(Locale.US)
        }
    }

    /** Çıktı doğrulaması: video akışı, süre uyumu, boyut, codec/pix_fmt/renk aralığı/örnekleme hızı ve tarih etiketi. */
    fun verifyOutput(
        plan: BuildPlan,
        source: MediaInfo,
        output: MediaInfo,
        outputSize: Long,
        expectDateTag: Boolean
    ): List<VerifyIssue> {
        val issues = mutableListOf<VerifyIssue>()
        if (output.videoCodec.isBlank() || output.width <= 0 || output.height <= 0) {
            issues += VerifyIssue.NoVideo
        }
        if (source.hasAudio && !output.hasAudio) issues += VerifyIssue.NoAudio
        if (outputSize <= 0L) issues += VerifyIssue.EmptySize
        // Hızlı test dönüşümünde (-t N) çıktı süresi kasıtlı olarak kısadır; süre kontrolü atlanır.
        if (plan.maxDurationSec == null && source.durationMs > 0 && output.durationMs > 0) {
            val tolerance = maxOf(1500L, (source.durationMs * 0.02).toLong())
            if (kotlin.math.abs(source.durationMs - output.durationMs) > tolerance) {
                issues += VerifyIssue.Duration(source.durationMs, output.durationMs)
            }
        }
        if (plan.expectedVideoCodec.isNotBlank() && output.videoCodec.isNotBlank() &&
            !output.videoCodec.equals(plan.expectedVideoCodec, ignoreCase = true)
        ) {
            issues += VerifyIssue.Codec(plan.expectedVideoCodec, output.videoCodec)
        }
        // Kayıpsız mod kaynağın tam renk aralığını korur; FFmpeg bunu yuvj420p diye adlandırır.
        val fullRangeOk = plan.expectColorRange.isBlank() && !plan.usedMediacodec &&
            output.pixFmt.equals("yuvj420p", ignoreCase = true)
        if (plan.expectYuv420p && output.pixFmt.isNotBlank() && !fullRangeOk &&
            !output.pixFmt.equals("yuv420p", ignoreCase = true)
        ) {
            issues += VerifyIssue.PixFmt("yuv420p", output.pixFmt)
        }
        if (plan.expectColorRange.isNotBlank() && output.colorRange.isNotBlank() &&
            !output.colorRange.equals(plan.expectColorRange, ignoreCase = true)
        ) {
            issues += VerifyIssue.ColorRange(plan.expectColorRange, output.colorRange)
        }
        if (plan.expectedSampleRate > 0 && output.hasAudio && output.sampleRate > 0 &&
            output.sampleRate != plan.expectedSampleRate
        ) {
            issues += VerifyIssue.SampleRate(plan.expectedSampleRate, output.sampleRate)
        }
        if (expectDateTag) {
            val hasDate = output.formatTags.keys.any {
                it.equals("creation_time", ignoreCase = true) ||
                    it.equals("com.apple.quicktime.creationdate", ignoreCase = true)
            }
            if (!hasDate) issues += VerifyIssue.DateMissing
        }
        return issues
    }
}
