package com.albus.minicameramp4fixer

import com.albus.minicameramp4fixer.core.AudioRepair
import com.albus.minicameramp4fixer.core.NoiseProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Beklenen zincirler PC sürümündeki build_audio_filter çıktısıdır; iki uygulama ayrışmamalı. */
class AudioRepairTest {
    private val align = "aresample=async=1:first_pts=0"

    private fun light(afftdn: String) =
        "highpass=f=80,$afftdn,asetpts=PTS-0.025/TB,loudnorm=I=-16:TP=-1.5:LRA=11,$align"

    private fun strong(afftdn: String) =
        "adeclick,highpass=f=100,highpass=f=100,$afftdn,asetpts=PTS-0.025/TB," +
            "equalizer=f=2800:t=q:w=0.9:g=3,loudnorm=I=-16:TP=-1.5:LRA=11,$align"

    @Test
    fun offOnlyAlignsTimestamps() {
        assertEquals(align, AudioRepair.filterChain(AudioRepair.LEVEL_OFF, NoiseProfile(-50.0, -20.0)))
        assertEquals(align, AudioRepair.filterChain("bilinmeyen"))
    }

    @Test
    fun unmeasuredNoiseIsTracked() {
        assertEquals(light("afftdn=nr=12:nf=-40:tn=1"), AudioRepair.filterChain(AudioRepair.LEVEL_LIGHT))
        assertEquals(strong("afftdn=nr=30:nf=-40:tn=1"), AudioRepair.filterChain(AudioRepair.LEVEL_STRONG))
    }

    @Test
    fun measuredNoiseSetsFloorAndResidual() {
        val noise = NoiseProfile(-52.34, -20.1)
        assertEquals(light("afftdn=nr=12:nf=-47.3:rf=-59.3"), AudioRepair.filterChain(AudioRepair.LEVEL_LIGHT, noise))
        assertEquals(strong("afftdn=nr=30:nf=-44.3:rf=-74.3"), AudioRepair.filterChain(AudioRepair.LEVEL_STRONG, noise))
    }

    @Test
    fun continuousSoundIsNotTreatedAsNoise() {
        val noise = NoiseProfile(-30.0, -27.5)
        assertEquals(strong("afftdn=nr=30:nf=-27.5:rf=-57.5"), AudioRepair.filterChain(AudioRepair.LEVEL_STRONG, noise))
    }

    @Test
    fun floorStaysInsideFilterLimits() {
        assertEquals(
            strong("afftdn=nr=30:nf=-76.0:rf=-80.0"),
            AudioRepair.filterChain(AudioRepair.LEVEL_STRONG, NoiseProfile(-84.0, -60.0))
        )
        assertEquals(
            strong("afftdn=nr=30:nf=-20.0:rf=-50.0"),
            AudioRepair.filterChain(AudioRepair.LEVEL_STRONG, NoiseProfile(-15.0, -5.0))
        )
    }

    @Test
    fun noiseReportIsParsed() {
        val report = (1..20).joinToString("\n") { "frame:$it\nlavfi.astats.Overall.RMS_level=${-60.0 + it}" } +
            "\nlavfi.astats.Overall.RMS_level=-inf\nlavfi.astats.Overall.RMS_level=-97.5"
        assertEquals(NoiseProfile(-57.0, -41.0), AudioRepair.parseNoiseReport(report))
        assertNull(AudioRepair.parseNoiseReport("lavfi.astats.Overall.RMS_level=-inf"))
        assertNull(AudioRepair.parseNoiseReport(""))
    }
}
