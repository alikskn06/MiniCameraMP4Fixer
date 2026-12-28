package com.albus.minicameramp4fixer.core

import java.io.BufferedOutputStream
import java.io.File
import java.util.Locale
import kotlin.math.log10
import kotlin.math.pow

/**
 * Takırtı temizleme: kameraya dokunma / çarpma seslerini bulur ve o anları kısar.
 *
 * Takırtı, 3-20 ms süren ve 1-8 kHz'i tam şiddetle dolduran bir patlamadır. Önce patlamaların
 * yeri bulunur, sonra yalnızca o anlarda orta ve tiz bantlar kısılır.
 * PC sürümündeki core/knocks.py ile birebir aynı kurallar.
 */
object KnockRepair {
    /** Karelerle [first, last) aralığı; bir kare 2 ms. */
    data class Knock(val first: Int, val last: Int)

    private const val SCAN_RATE = 16000
    private const val FRAME = 32
    private const val SCAN_FILTER =
        "highpass=f=2500,highpass=f=2500,aresample=16000,aformat=channel_layouts=mono"

    private const val THRESHOLD_DB = 18.0 // çevresindeki sesten en az bu kadar güçlü olmalı
    private const val MIN_LEVEL_DB = -36.0 // bundan zayıf patlamalar duyulmaz
    private const val MAX_FRAMES = 12 // daha uzun olaylar "s", "ş" gibi konuşma sesleridir
    private const val GAP = 2 // bu kadar kısa ara aynı olaya sayılır
    private const val BLOCK = 25 // çevre seviyesi 50 ms'de bir güncellenir
    private const val REACH = 75 // çevre: önceki ve sonraki 150 ms

    private const val GAIN_RATE = 4000
    private const val RAMP = 6 // kısılmaya giriş / çıkış (1,5 ms)
    private const val GAIN_TAIL_SECONDS = 5
    private const val DUCK_MID_DB = -20.0
    private const val DUCK_HIGH_DB = -35.0

    fun scanArgs(inputPath: String, pcmPath: String): List<String> = listOf(
        "-y", "-hide_banner", "-nostdin", "-i", inputPath, "-map", "0:a:0", "-vn",
        "-af", SCAN_FILTER, "-f", "s16le", pcmPath
    )

    /** 16 bit mono PCM dosyasının 2 ms'lik karelerinin seviyesi (dB). */
    fun frameLevels(pcm: File): DoubleArray {
        val levels = DoubleArray((pcm.length() / (2 * FRAME)).toInt())
        val scale = FRAME * 32768.0 * 32768.0
        val buffer = ByteArray(2 * FRAME)
        pcm.inputStream().buffered(1 shl 16).use { input ->
            for (i in levels.indices) {
                var read = 0
                while (read < buffer.size) {
                    val n = input.read(buffer, read, buffer.size - read)
                    if (n < 0) break
                    read += n
                }
                var power = 0.0
                for (k in 0 until FRAME) {
                    val v = ((buffer[2 * k + 1].toInt() shl 8) or (buffer[2 * k].toInt() and 255)).toDouble()
                    power += v * v
                }
                levels[i] = 10 * log10(power / scale + 1e-10)
            }
        }
        return levels
    }

    /** Kare seviyelerinden takırtıların yerini bulur. */
    fun findKnocks(levels: DoubleArray): List<Knock> {
        val count = levels.size
        val loud = BooleanArray(count)
        for (block in 0 until count step BLOCK) {
            val around = levels.copyOfRange(maxOf(0, block - REACH), minOf(count, block + BLOCK + REACH))
            around.sort()
            val limit = maxOf(MIN_LEVEL_DB, around[around.size / 2] + THRESHOLD_DB)
            for (i in block until minOf(count, block + BLOCK)) loud[i] = levels[i] > limit
        }
        val knocks = mutableListOf<Knock>()
        var index = 0
        while (index < count) {
            if (!loud[index]) {
                index++
                continue
            }
            var end = index + 1
            while ((end..end + GAP).any { it < count && loud[it] }) end++
            if (end - index <= MAX_FRAMES) {
                var first = maxOf(0, index - 1)
                val previous = knocks.lastOrNull()
                if (previous != null && first <= previous.last) {
                    first = previous.first
                    knocks.removeAt(knocks.lastIndex)
                }
                knocks += Knock(first, minOf(count, end + 1))
            }
            index = end
        }
        return knocks
    }

    /** Takırtıda 1, diğer anlarda 0 olan kısma eğrisini WAV olarak yazar. */
    fun writeGain(target: File, knocks: List<Knock>, totalFrames: Int) {
        val step = GAIN_RATE * FRAME / SCAN_RATE
        val curve = ShortArray(totalFrames * step + GAIN_TAIL_SECONDS * GAIN_RATE)
        for (knock in knocks) {
            val low = knock.first * step
            val high = knock.last * step
            for (i in maxOf(0, low - RAMP) until minOf(curve.size, high + RAMP)) {
                val distance = maxOf(low - i, i - high + 1, 0)
                curve[i] = maxOf(curve[i].toInt(), 32767 * (RAMP - distance) / RAMP).toShort()
            }
        }
        BufferedOutputStream(target.outputStream(), 1 shl 16).use { out ->
            fun int(value: Int, bytes: Int) = repeat(bytes) { out.write(value shr (8 * it) and 255) }
            val dataSize = curve.size * 2
            out.write("RIFF".toByteArray())
            int(36 + dataSize, 4)
            out.write("WAVEfmt ".toByteArray())
            int(16, 4)
            int(1, 2) // PCM
            int(1, 2) // mono
            int(GAIN_RATE, 4)
            int(GAIN_RATE * 2, 4)
            int(2, 2)
            int(16, 2)
            out.write("data".toByteArray())
            int(dataSize, 4)
            curve.forEach { int(it.toInt(), 2) }
        }
    }

    /** Kısma eğrisini orta ve tiz bantlara uygulayan filtre. Yol uygulamanın önbelleğindedir. */
    fun repairFilter(gainPath: String): String {
        val mid = String.format(Locale.US, "%.4f", 1 - 10.0.pow(DUCK_MID_DB / 20))
        val high = String.format(Locale.US, "%.4f", 1 - 10.0.pow(DUCK_HIGH_DB / 20))
        return "aresample=48000,acrossover=split=900 2500:order=4th[kl][km][kh];" +
            "amovie=$gainPath,aresample=48000,asplit[g1][g2];" +
            "[km]asplit[km1][km2];[kh]asplit[kh1][kh2];" +
            "[km2][g1]amultiply,volume=-$mid[kmx];[kh2][g2]amultiply,volume=-$high[khx];" +
            "[kl][km1][kmx][kh1][khx]amix=inputs=5:normalize=0:duration=first"
    }
}
