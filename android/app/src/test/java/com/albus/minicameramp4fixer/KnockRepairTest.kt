package com.albus.minicameramp4fixer

import com.albus.minicameramp4fixer.core.AudioRepair
import com.albus.minicameramp4fixer.core.KnockRepair
import com.albus.minicameramp4fixer.core.KnockRepair.Knock
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Beklenen değerler tests/test_command.py içindeki test_knocks ile aynıdır. */
class KnockRepairTest {
    @Test
    fun shortBurstsAreFoundAndLongSoundsAreKept() {
        val levels = DoubleArray(1000) { -60.0 }
        for (i in 100..103) levels[i] = -10.0
        for (i in 300..339) levels[i] = -20.0
        levels[500] = -39.0
        levels[700] = -15.0
        levels[702] = -15.0
        assertEquals(listOf(Knock(99, 105), Knock(699, 704)), KnockRepair.findKnocks(levels))
        assertTrue(KnockRepair.findKnocks(DoubleArray(0)).isEmpty())
    }

    @Test
    fun frameLevelsAreReadFromPcm() = withTempFile { file ->
        file.writeBytes(ByteArray(64) + ByteArray(64) { if (it % 2 == 1) 0x80.toByte() else 0 } + ByteArray(1))
        val levels = KnockRepair.frameLevels(file)
        assertEquals(2, levels.size)
        assertTrue(levels[0] < -99)
        assertEquals(0.0, levels[1], 0.01)
    }

    @Test
    fun gainCurveIsAValidWavWithSoftEdges() = withTempFile { file ->
        KnockRepair.writeGain(file, listOf(Knock(5, 7)), 20)
        val wav = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(4000, wav.getInt(24))
        assertEquals(2 * (20 * 8 + 5 * 4000), wav.getInt(40))
        fun at(i: Int) = wav.getShort(44 + 2 * i).toInt()
        assertEquals(listOf(0, 32767, 32767, 0), listOf(at(33), at(40), at(55), at(62)))
        assertTrue(at(36) in 1..32766)
    }

    @Test
    fun knocksAreRemovedBeforeNoise() {
        val chain = AudioRepair.filterChain(AudioRepair.LEVEL_LIGHT, null, "/c/g.wav")
        assertTrue(chain.startsWith("aresample=48000,acrossover=") && "amovie=/c/g.wav," in chain)
        assertTrue(chain.indexOf("amix") < chain.indexOf("afftdn"))
        assertFalse("amovie" in AudioRepair.filterChain(AudioRepair.LEVEL_OFF, null, "/c/g.wav"))
    }

    private fun withTempFile(block: (File) -> Unit) {
        val file = File.createTempFile("knock", ".bin")
        try {
            block(file)
        } finally {
            file.delete()
        }
    }
}
