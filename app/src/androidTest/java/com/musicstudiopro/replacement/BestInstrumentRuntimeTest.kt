package com.musicstudiopro.replacement

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.musicstudiopro.BasicPitchEngine
import com.musicstudiopro.FluidSynthEngine
import com.musicstudiopro.MidiWriter
import com.musicstudiopro.soundpacks.SoundFontPresets
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class BestInstrumentRuntimeTest {
    @Test fun historyRoundTripAndConfirmation() {
        val a=ReplacementSession.Instrument("/a.sf2",0,0)
        val b=ReplacementSession.Instrument("/a.sf2",0,40)
        val c=ReplacementSession.Instrument("/b.sf2",0,0)
        val h=BestInstrumentHistory(listOf(a,b,c)).mark(listOf(a))
        val json=BestInstrumentHistory.encode(mapOf("piano" to h,"guitar" to BestInstrumentHistory(listOf(c))))
        val loaded=BestInstrumentHistory.decode(json,setOf("piano","guitar"))
        assertEquals(h,loaded["piano"])
        assertEquals(listOf(b,c),loaded.getValue("piano").remaining(setOf(a,b,c)))
        assertEquals(listOf(c),h.remaining(setOf(a,c)))
        assertTrue(h.mark(listOf(b,c)).remaining(setOf(a,b,c)).isEmpty())
        assertEquals(listOf(c),loaded.getValue("guitar").remaining(setOf(c)))
        assertTrue(BestInstrumentHistory.decode(null,setOf("piano")).isEmpty())
        val session=ReplacementSession(listOf("piano"),true)
        session.select("piano",a,force=true)
        val ticket=session.previewTicket("piano")
        assertFalse(session.snapshot().single().confirmed)
        assertTrue(session.previewRendered(ticket))
        session.confirm("piano")
        assertTrue(session.snapshot().single().confirmed)
        session.select("piano",b,force=true)
        assertFalse(session.snapshot().single().confirmed)
        assertFalse(session.previewRendered(ticket))
        assertTrue(session.previewRendered(session.previewTicket("piano")))
        session.keepOriginal("piano")
        assertNull(session.snapshot().single().instrument)
        assertTrue(session.snapshot().single().confirmed)
        session.select("piano",a,force=true)
        session.previewRendered(session.previewTicket("piano"))
        session.confirm("piano")
        session.select("piano",a,force=true)
        assertFalse(session.snapshot().single().confirmed)
    }

    @Test fun sameMidiAudioRanking() {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val dir=java.nio.file.Files.createTempDirectory(ctx.cacheDir.toPath(),"best-test-").toFile()
        try {
            val sf=File(dir,"test.sf2")
            ctx.assets.open("soundfonts/GeneralUser-GS.sf2").use { input -> sf.outputStream().use { input.copyTo(it) } }
            val m=File(dir,"original.mid")
            val notes=listOf(BasicPitchEngine.Note(0.0,0.8,60,90,emptyList()),
                BasicPitchEngine.Note(1.0,1.8,64,90,emptyList()))
            MidiWriter.write(notes,m)
            val parsed=BestInstrumentEngine.notes(m){false}
            assertEquals(2,parsed.size)
            assertEquals(60,parsed.first().pitch)
            assertEquals(0.8,parsed.first().end,0.002)
            val pcm=File(dir,"original.pcm")
            val frames=44100L*3
            FluidSynthEngine().render(sf,m,pcm,44100,44100L*15,0,0)
            java.io.RandomAccessFile(pcm,"rw").use { it.setLength(frames*4) }
            val wav=FullTrackRenderer(File(dir,"mix")).render(listOf(PcmMixRenderer.Track(pcm)),44100,frames)
            val presets=SoundFontPresets.read(sf)
            fun candidate(program:Int):BestInstrumentEngine.Candidate {
                val preset=presets.first { it.bank==0 && it.program==program }
                return BestInstrumentEngine.Candidate(ReplacementSession.Instrument(sf.absolutePath,0,program),InstrumentSynthesis.Choice(sf,preset))
            }
            val piano=candidate(0);val violin=candidate(40)
            val ranked=BestInstrumentEngine(ctx).rank("piano",wav,m,listOf(violin,piano),{false},classify=false)
            assertEquals(listOf(piano.instrument,violin.instrument),ranked)
        } finally { dir.deleteRecursively() }
    }
}
