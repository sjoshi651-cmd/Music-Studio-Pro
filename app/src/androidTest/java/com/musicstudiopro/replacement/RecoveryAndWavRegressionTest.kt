package com.musicstudiopro.replacement

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.musicstudiopro.MidiWriter
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class RecoveryAndWavRegressionTest {
    @Test fun invalidSameSizeCachedWavIsRebuilt() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.cacheDir,"wav-check-"+UUID.randomUUID())
        check(dir.mkdirs())
        try {
            val pcm=File(dir,"track.pcm").apply { writeBytes(byteArrayOf(1,0,2,0,3,0,4,0)) }
            val cache=File(dir,"mix")
            val renderer=FullTrackRenderer(cache)
            val tracks=listOf(PcmMixRenderer.Track(pcm))
            val output=renderer.render(tracks,44100,2)
            assertEquals(2L,AlignedWav.frames(output))
            RandomAccessFile(output,"rw").use { it.writeBytes("FAIL") }
            assertFalse(AlignedWav.valid(output,44100,2))
            assertEquals(output,renderer.render(tracks,44100,2))
            assertTrue(AlignedWav.valid(output,44100,2))
            assertFalse(AlignedWav.valid(output,48000,2))
            assertFalse(AlignedWav.valid(output,44100,3))
        } finally { dir.deleteRecursively() }
    }

    @Test fun completedSessionRecoversDraftChoicesAndRejectsChangedFiles() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs=context.getSharedPreferences("midi-recovery",android.content.Context.MODE_PRIVATE)
        val prior=prefs.getString("completed-replacement",null)
        val pending=prefs.getString("pending",null)
        val id=UUID.randomUUID().toString().replace("-","").repeat(2)
        val stems=File(context.filesDir,"stems/test-"+id)
        val midiDir=File(context.filesDir,"midi/"+id)
        check(stems.mkdirs() && midiDir.mkdirs())
        try {
            val pcm=File(stems,"sample.pcm").apply { writeBytes(byteArrayOf(0,0,0,0)) }
            val wav=FullTrackRenderer(stems).render(listOf(PcmMixRenderer.Track(pcm)),44100,1)
            val midi=File(midiDir,"piano.mid")
            MidiWriter.write(emptyList(),midi)
            val recovery=ReplacementRecovery(context)
            recovery.complete(id,mapOf("piano" to wav),mapOf("piano" to midi),"content://test/original")
            val session=ReplacementSession(listOf("piano"),true)
            val instrument=ReplacementSession.Instrument("test-bank",0,42)
            session.select("piano",instrument)
            recovery.saveChoices(id,session.snapshot())
            val restored=recovery.load()
            assertEquals(id,restored.id)
            assertEquals("content://test/original",restored.sourceUri)
            assertEquals(instrument,restored.choices["piano"])
            assertEquals(midi.canonicalFile,restored.midi["piano"])
            midi.appendBytes(byteArrayOf(0))
            assertTrue(runCatching { recovery.load() }.isFailure)
        } finally {
            val edit=prefs.edit()
            if(prior==null) edit.remove("completed-replacement") else edit.putString("completed-replacement",prior)
            if(pending==null) edit.remove("pending") else edit.putString("pending",pending)
            check(edit.commit())
            stems.deleteRecursively()
            midiDir.deleteRecursively()
        }
    }
}
