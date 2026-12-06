package com.musicstudiopro

import com.musicstudiopro.replacement.VerifiedWavExport
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.IOException
import java.security.MessageDigest

class VerifiedWavExportRegressionTest {
    @Test fun multiBlockCopyAndReadbackMatch() {
        val input = ByteArray(65536*3+17) { (it*31).toByte() }
        val output = ByteArrayOutputStream()
        val fingerprint = VerifiedWavExport.transfer(ByteArrayInputStream(input),output)
        assertEquals(input.size.toLong(),fingerprint.bytes)
        assertEquals(MessageDigest.getInstance("SHA-256").digest(input).toList(),fingerprint.sha256)
        assertArrayEquals(input,output.toByteArray())
        assertEquals(fingerprint,VerifiedWavExport.transfer(ByteArrayInputStream(output.toByteArray())))
    }

    @Test fun rejectsTruncationAndSameLengthCorruptionByFingerprint() {
        val input = ByteArray(65537) { (it*7).toByte() }
        val expected = VerifiedWavExport.transfer(ByteArrayInputStream(input))
        val shortened = VerifiedWavExport.transfer(ByteArrayInputStream(input.copyOf(input.size-1)))
        val altered = input.copyOf().apply { this[65536] = (this[65536].toInt() xor 1).toByte() }
        val corrupt = VerifiedWavExport.transfer(ByteArrayInputStream(altered))
        assertNotEquals(expected,shortened)
        assertEquals(expected.bytes,corrupt.bytes)
        assertNotEquals(expected.sha256,corrupt.sha256)
    }

    @Test fun zeroProgressReadFails() {
        val source = object : InputStream() {
            override fun read(): Int = 0
            override fun read(b: ByteArray,off: Int,len: Int): Int = 0
        }
        try {
            VerifiedWavExport.transfer(source)
            fail("Expected zero-progress failure")
        } catch (_: IOException) { }
    }

    @Test fun outputFailureIsNotReportedAsSuccess() {
        val output = object : OutputStream() {
            override fun write(b: Int) { throw IOException("Storage full") }
        }
        try {
            VerifiedWavExport.transfer(ByteArrayInputStream(ByteArray(100)),output)
            fail("Expected write failure")
        } catch (e: IOException) { assertEquals("Storage full",e.message) }
    }
}
