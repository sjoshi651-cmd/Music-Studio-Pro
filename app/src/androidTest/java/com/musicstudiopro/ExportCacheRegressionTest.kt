package com.musicstudiopro

import androidx.test.platform.app.InstrumentationRegistry
import com.musicstudiopro.replacement.ExportWavValidation
import com.musicstudiopro.replacement.OrphanPreviewCleanup
import com.musicstudiopro.replacement.PreviewFileOwnership
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ExportCacheRegressionTest {
    private fun sandbox(block: (File)->Unit) {
        val root=InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val dir=File(root,"regression-"+java.util.UUID.randomUUID())
        check(dir.mkdirs())
        try { block(dir) } finally { dir.deleteRecursively() }
    }
    @Test fun midiRejectsMissingEndAndTruncation() = sandbox { dir ->
        val f=File(dir,"test.mid")
        MidiWriter.write(emptyList(),f)
        assertTrue(MidiCacheValidation.complete(f))
        val bytes=f.readBytes()
        f.writeBytes(bytes.copyOf(bytes.size-1))
        assertFalse(MidiCacheValidation.complete(f))
        bytes[bytes.size-2]=0x2e
        f.writeBytes(bytes)
        assertFalse(MidiCacheValidation.complete(f))
    }
    @Test fun wavRejectsIncorrectHeaderAndLength() = sandbox { dir ->
        val f=File(dir,"test.wav")
        val b=ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(40).put("WAVEfmt ".toByteArray())
        b.putInt(16).putShort(1).putShort(2).putInt(44100).putInt(176400)
        b.putShort(4).putShort(16).put("data".toByteArray()).putInt(4).putInt(0)
        f.writeBytes(b.array())
        ExportWavValidation.validate(f)
        f.writeBytes(b.array().copyOf(47))
        assertTrue(runCatching { ExportWavValidation.validate(f) }.isFailure)
        b.putInt(24,48000)
        f.writeBytes(b.array())
        assertTrue(runCatching { ExportWavValidation.validate(f) }.isFailure)
    }
    @Test fun exportLeaseProtectsClosedPreview() = sandbox { dir ->
        val f=File(dir,"preview-123.wav").apply { writeText("test") }
        PreviewFileOwnership.retain(f)
        PreviewFileOwnership.retain(f)
        PreviewFileOwnership.closePreview(f)
        assertTrue(f.exists())
        PreviewFileOwnership.release(f)
        assertTrue(f.exists())
        PreviewFileOwnership.release(f)
        assertFalse(f.exists())
    }
    @Test fun orphanSweepPreservesPendingRecentAndUnrelatedFiles() = sandbox { dir ->
        val now=System.currentTimeMillis()
        fun old(name:String)=File(dir,name).apply {
            writeText("test")
            assertTrue(setLastModified(now-48L*60*60*1000))
        }
        val orphan=old("preview-123.wav")
        val pending=old("preview-456.wav")
        val unrelated=old("original.wav")
        val recent=File(dir,"preview-789.wav").apply { writeText("test") }
        val work=File(dir,"replacement-work-12345678-1234-1234-1234-123456789abc")
        assertTrue(work.mkdir())
        File(work,"track-0.pcm").writeText("test")
        assertTrue(work.setLastModified(now-48L*60*60*1000))
        OrphanPreviewCleanup.sweep(dir,pending,now)
        assertFalse(orphan.exists())
        assertFalse(work.exists())
        assertTrue(pending.exists())
        assertTrue(unrelated.exists())
        assertTrue(recent.exists())
    }
}
