package com.musicstudiopro

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.musicstudiopro.replacement.PercussionMidiWriter
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class PercussionMidiRegressionTest {
    @Test fun writesChannelTenWithCorrectTiming() {
        val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "drum-test-"+java.util.UUID.randomUUID())
        assertTrue(dir.mkdirs())
        try {
            val file = File(dir, "test.mid")
            PercussionMidiWriter.write(listOf(
                PercussionMidiWriter.Hit(0.0, 36, 100),
                PercussionMidiWriter.Hit(0.5, 38, 90)), file)
            val bytes = file.readBytes()
            assertEquals("MThd", String(bytes,0,4,Charsets.US_ASCII))
            assertEquals("MTrk", String(bytes,14,4,Charsets.US_ASCII))
            val expected = byteArrayOf(0,0x99.toByte(),36,100,48,0x89.toByte(),36,0,
                0x83.toByte(),0x30,0x99.toByte(),38,90,48,0x89.toByte(),38,0)
            assertArrayEquals(expected, bytes.copyOfRange(29,46))
        } finally { dir.deleteRecursively() }
    }
    @Test fun rejectsInvalidVelocityWithoutOutput() {
        val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "drum-invalid-"+java.util.UUID.randomUUID())
        assertTrue(dir.mkdirs())
        try {
            val file = File(dir,"invalid.mid")
            assertTrue(runCatching {
                PercussionMidiWriter.write(listOf(PercussionMidiWriter.Hit(0.0,36,128)),file)
            }.isFailure)
            assertFalse(file.exists())
        } finally { dir.deleteRecursively() }
    }
}
