package com.albus.minicameramp4fixer

import com.albus.minicameramp4fixer.core.RiffReader
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class RiffReaderTest {

    private fun chunk(id: String, body: ByteArray): ByteArray =
        ByteBuffer.allocate(8 + body.size).order(ByteOrder.LITTLE_ENDIAN)
            .put(id.toByteArray()).putInt(body.size).put(body).array()

    private fun list(type: String, vararg parts: ByteArray): ByteArray =
        chunk("LIST", parts.fold(type.toByteArray()) { all, part -> all + part })

    private fun streamHeader(type: String, handler: String, rate: Int, length: Int): ByteArray =
        chunk("strh", ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(type.toByteArray()); put(handler.toByteArray())
            putInt(20, 1); putInt(24, rate); putInt(32, length)
        }.array())

    /** Gerçek kameranın yazdığı düzen: MJPEG 30 fps, 362 kare, 16 baytlık PCM ses başlığı. */
    @Test
    fun cameraHeaderGivesDurationAndAudio() {
        val videoFormat = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0, 40); putInt(4, 1920); putInt(8, 1080); position(16); put("MJPG".toByteArray())
        }.array()
        val audioFormat = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16).array()
        val avi = chunk("RIFF", "AVI ".toByteArray() + list(
            "hdrl",
            list("strl", streamHeader("vids", "MJPG", 30, 362), chunk("strf", videoFormat)),
            list("strl", streamHeader("auds", "\u0001\u0000\u0000\u0000", 16000, 192640), chunk("strf", audioFormat))
        ))

        val info = RiffReader.readStream(avi.inputStream())!!

        assertEquals(12066L, info.durationMs)
        assertEquals("mjpeg", info.videoCodec)
        assertEquals("pcm_s16le", info.audioCodec)
        assertEquals(16000, info.sampleRate)
        assertEquals(1, info.channels)
    }
}
