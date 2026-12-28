package com.albus.minicameramp4fixer

import com.albus.minicameramp4fixer.core.AudioRepair
import com.albus.minicameramp4fixer.core.NoiseProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Beklenen zincirler PC sürümündeki build_audio_filter çıktısıdır; iki uygulama ayrışmamalı. */
class AudioRepairTest {
    private val align = "aresample=async=1:first_pts=0"

    // Gerçek bir mini kameradan ölçülen gürültü (tests/test_command.py ile aynı değerler)
    private val camera = NoiseProfile(
        listOf(-41.7, -40.3, -41.2, -41.5, -42.7, -42.0, -41.3, -42.5, -50.7, -62.9, -67.9), 19.0
    )
    private val cameraBands = "22|23|20|18|15|14|13|10|0|-14|-24|-24|-24|-24|-24"
    private val flatBands = "12|11|9|7|5|3|2|0|-2|-4|-9|-9|-9|-9|-9"

    private fun flat(level: Double, spread: Double = 60.0) =
        NoiseProfile(List(AudioRepair.NOISE_BANDS) { level }, spread)

    private fun profiled(nr: Int, nf: Int, bands: String) =
        "aresample=48000,afftdn=nr=$nr:nf=$nf:rf=-80:nt=custom:bn=$bands"

    private fun light(afftdn: String) =
        "highpass=f=100,highpass=f=100,$afftdn,asetpts=PTS-0.025/TB,loudnorm=I=-16:TP=-1.5:LRA=11,$align"

    private fun strong(afftdn: String) =
        "adeclick,highpass=f=100,highpass=f=100,$afftdn,asetpts=PTS-0.025/TB," +
            "equalizer=f=2800:t=q:w=0.9:g=3,loudnorm=I=-16:TP=-1.5:LRA=11,$align"

    @Test
    fun offOnlyAlignsTimestamps() {
        assertEquals(align, AudioRepair.filterChain(AudioRepair.LEVEL_OFF, camera))
        assertEquals(align, AudioRepair.filterChain("bilinmeyen"))
    }

    @Test
    fun unmeasuredNoiseIsTracked() {
        assertEquals(light("afftdn=nr=12:nf=-40:tn=1"), AudioRepair.filterChain(AudioRepair.LEVEL_LIGHT))
        assertEquals(strong("afftdn=nr=24:nf=-40:tn=1"), AudioRepair.filterChain(AudioRepair.LEVEL_STRONG))
    }

    @Test
    fun measuredNoiseSetsBandProfile() {
        assertEquals(light(profiled(12, -33, cameraBands)), AudioRepair.filterChain(AudioRepair.LEVEL_LIGHT, camera))
        assertEquals(strong(profiled(24, -30, cameraBands)), AudioRepair.filterChain(AudioRepair.LEVEL_STRONG, camera))
    }

    @Test
    fun continuousSoundIsNotTreatedAsNoise() {
        assertEquals(
            strong(profiled(24, -42, flatBands)), AudioRepair.filterChain(AudioRepair.LEVEL_STRONG, flat(-60.0, 1.5))
        )
    }

    @Test
    fun floorStaysInsideFilterLimits() {
        assertEquals(strong(profiled(24, -20, flatBands)), AudioRepair.filterChain(AudioRepair.LEVEL_STRONG, flat(-10.0)))
        assertEquals(light(profiled(12, -80, flatBands)), AudioRepair.filterChain(AudioRepair.LEVEL_LIGHT, flat(-100.0)))
    }

    @Test
    fun noiseReportIsParsed() {
        fun window(level: String) =
            (1..AudioRepair.NOISE_BANDS).joinToString("\n") { "lavfi.astats.$it.RMS_level=$level" }
        val report = (1..20).map { "${-60.0 + it}" }.plus(listOf("-inf", "-97.5")).joinToString("\n") { window(it) }
        val profile = AudioRepair.parseNoiseReport(report)!!
        assertEquals(List(AudioRepair.NOISE_BANDS) { -57.0 }, profile.floors)
        assertEquals(16.0, profile.spread, 0.001)
        assertNull(AudioRepair.parseNoiseReport(List(20) { window("-inf") }.joinToString("\n")))
        assertNull(AudioRepair.parseNoiseReport(""))
    }
}
