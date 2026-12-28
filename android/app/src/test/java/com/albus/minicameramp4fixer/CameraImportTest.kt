package com.albus.minicameramp4fixer

import com.albus.minicameramp4fixer.core.CameraImport
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

class CameraImportTest {
    private val data = ByteArray(2_500_000) { (it * 31).toByte() }

    @Test
    fun copyKeepsEveryByteAndReportsHash() {
        val out = ByteArrayOutputStream()
        var reported = 0L
        val (count, hash) = CameraImport.copyHashed(ByteArrayInputStream(data), out) { reported += it }
        assertArrayEquals(data, out.toByteArray())
        assertEquals(data.size.toLong(), count)
        assertEquals(count, reported)
        assertEquals(MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }, hash)
    }

    @Test
    fun singleChangedByteIsDetected() {
        val broken = data.clone().also { it[1_700_000]++ }
        fun hash(bytes: ByteArray) = CameraImport.copyHashed(ByteArrayInputStream(bytes), null) {}.second
        assertNotEquals(hash(data), hash(broken))
    }

    @Test
    fun cameraIsClearedOnlyWhenEverythingWasVerified() {
        assertTrue(CameraImport.mayDelete(selected = 5, compared = 5, failed = 0, cancelled = false))
        assertFalse(CameraImport.mayDelete(selected = 5, compared = 5, failed = 1, cancelled = false))
        assertFalse(CameraImport.mayDelete(selected = 5, compared = 4, failed = 0, cancelled = false))
        assertFalse(CameraImport.mayDelete(selected = 5, compared = 5, failed = 0, cancelled = true))
        assertFalse(CameraImport.mayDelete(selected = 0, compared = 0, failed = 0, cancelled = false))
    }
}
