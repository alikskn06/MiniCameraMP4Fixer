package com.albus.minicameramp4fixer

import com.albus.minicameramp4fixer.core.AudioRepair
import com.albus.minicameramp4fixer.core.BuildPlan
import com.albus.minicameramp4fixer.core.ConversionSettings
import com.albus.minicameramp4fixer.core.MediaEngine
import com.albus.minicameramp4fixer.core.MediaInfo
import com.albus.minicameramp4fixer.core.MetadataHelper
import com.albus.minicameramp4fixer.core.NoiseProfile
import com.albus.minicameramp4fixer.core.StorageHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BuildArgsTest {
    private val source = MediaInfo(
        durationMs = 10_000, videoCodec = "mjpeg", width = 1280, height = 720, pixFmt = "yuvj420p",
        hasAudio = true, audioCodec = "pcm_s16le", channels = 1, sampleRate = 16000
    )

    private fun plan(
        settings: ConversionSettings,
        info: MediaInfo = source,
        noise: NoiseProfile? = null
    ): BuildPlan = MediaEngine.buildArgs(
        settings, info, "in.avi", "out.mp4", 0, emptyMap(), false, true, null, noise
    )

    private fun BuildPlan.valueOf(flag: String): String? =
        args.indexOf(flag).takeIf { it >= 0 }?.let { args[it + 1] }

    @Test
    fun audioIsUntouchedByDefault() {
        val plan = plan(ConversionSettings())
        assertFalse(plan.enhanceAudio)
        assertEquals("aresample=async=1:first_pts=0", plan.valueOf("-af"))
        assertTrue(plan(ConversionSettings(), source.copy(audioCodec = "aac")).audioCopied)
    }

    @Test
    fun audioRepairReencodesEvenAac() {
        val noise = NoiseProfile(List(AudioRepair.NOISE_BANDS) { -50.0 })
        val plan = plan(
            ConversionSettings(audioLevel = AudioRepair.LEVEL_STRONG), source.copy(audioCodec = "aac"), noise
        )
        assertTrue(plan.enhanceAudio)
        assertFalse(plan.audioCopied)
        assertEquals(AudioRepair.filterChain(AudioRepair.LEVEL_STRONG, noise), plan.valueOf("-af"))
        assertEquals("44100", plan.valueOf("-ar"))
    }

    @Test
    fun cpuModesUseSharedPresets() {
        val grain = plan(ConversionSettings(mode = ConversionSettings.MODE_RETRO_GRAIN))
        assertEquals(listOf("13", "fast", "grain"), listOf("-crf", "-preset", "-tune").map { grain.valueOf(it) })
        val lossless = plan(ConversionSettings(mode = ConversionSettings.MODE_LOSSLESS))
        assertEquals(listOf("0", "superfast", null), listOf("-crf", "-preset", "-profile:v").map { lossless.valueOf(it) })
    }

    /** Kayıpsız çıktı tam aralıkta (yuvj420p) kalır; bu bir doğrulama hatası değildir. */
    @Test
    fun fullRangeOutputIsAcceptedOnlyInLossless() {
        val output = MediaInfo(videoCodec = "h264", width = 640, height = 480, pixFmt = "yuvj420p")
        fun issues(mode: String) = MetadataHelper.verifyOutput(
            plan(ConversionSettings(mode = mode)), MediaInfo(), output, 1L, false
        )
        assertTrue(issues(ConversionSettings.MODE_LOSSLESS).isEmpty())
        assertEquals(1, issues(ConversionSettings.MODE_RETRO_GRAIN).size)
    }

    @Test
    fun threeModesWithRetroDefaultCopyCompatibleH264() {
        val modes = listOf(
            ConversionSettings.MODE_RETRO_GRAIN, ConversionSettings.MODE_RETRO_FAST, ConversionSettings.MODE_LOSSLESS
        )
        assertEquals(modes, MediaEngine.ALL_MODES)
        assertEquals(modes, MediaEngine.MODE_METAS.map { it.id })
        assertEquals(modes.first(), ConversionSettings().mode)
        val h264 = source.copy(videoCodec = "h264", pixFmt = "yuv420p")
        modes.forEach { mode ->
            assertFalse(plan(ConversionSettings(mode = mode)).copyVideo)
            assertTrue(plan(ConversionSettings(mode = mode), h264).copyVideo)
        }
    }

    @Test
    fun savedRemovedModesFallBackToRemainingOnes() {
        MediaEngine.ALL_MODES.forEach { assertEquals(it, ConversionSettings.normalizeMode(it)) }
        listOf("smart", "quality", "balanced").forEach {
            assertEquals(ConversionSettings.MODE_RETRO_FAST, ConversionSettings.normalizeMode(it))
        }
        listOf("container", null, "x").forEach {
            assertEquals(ConversionSettings.MODE_RETRO_GRAIN, ConversionSettings.normalizeMode(it))
        }
    }

    @Test
    fun silentVideoSkipsAudioRepair() {
        val strong = ConversionSettings(audioLevel = AudioRepair.LEVEL_STRONG)
        val silent = plan(strong, source.copy(hasAudio = false))
        assertFalse(silent.enhanceAudio)
        assertFalse(silent.args.contains("-af"))
    }

    @Test
    fun disabledMetadataTransferCopiesNoSourceTags() {
        val off = plan(ConversionSettings(copyMetadata = false)).args.filter { it.startsWith("-map_metadata") }
        assertEquals(listOf("-map_metadata"), off)
        assertEquals("-1", plan(ConversionSettings(copyMetadata = false)).valueOf("-map_metadata"))
        assertEquals("0", plan(ConversionSettings()).valueOf("-map_metadata"))
    }

    @Test
    fun namesProducedInThisQueueAreNotReused() {
        assertEquals("a.mp4", StorageHelper.firstUnreservedName("a.mp4", emptySet()))
        assertEquals("a_1.mp4", StorageHelper.firstUnreservedName("a.mp4", setOf("a.mp4")))
        assertEquals("A_2.mp4", StorageHelper.firstUnreservedName("A.mp4", setOf("a.mp4", "a_1.mp4")))
    }
}
