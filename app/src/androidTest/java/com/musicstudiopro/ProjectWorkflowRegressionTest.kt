package com.musicstudiopro

import android.content.ContextWrapper
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.musicstudiopro.replacement.FullTrackRenderer
import com.musicstudiopro.replacement.PcmMixRenderer
import com.musicstudiopro.replacement.ReplacementMixEngine
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ProjectWorkflowRegressionTest {
    private fun scratch(action:(File)->Unit) {
        val root=File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,"project-test-"+UUID.randomUUID())
        check(root.mkdirs());try { action(root) } finally { root.deleteRecursively() }
    }

    @Test fun namedProjectRoundTripAndOriginalCopy() = scratch { root ->
        val target=InstrumentationRegistry.getInstrumentation().targetContext
        val context=object:ContextWrapper(target) { override fun getFilesDir():File=root }
        val source=File(root,"song.wav").apply { writeBytes(byteArrayOf(1,2,3,4)) }
        val store=ProjectStore(context)
        val stems=File(root,"stems").apply { mkdir() }
        val stem=File(stems,"piano.wav").apply { writeBytes(byteArrayOf(1,2)) }
        val first=store.save(null,"First",Uri.fromFile(source),JSONObject().put("step",4)
            .put("stems",store.encode(mapOf("piano" to stem)))) { false }
        val second=store.save(null,"Second",Uri.fromFile(source),JSONObject().put("step",1)) { false }
        assertNotEquals(first.id,second.id)
        source.delete()
        val reloaded=ProjectStore(context).load(first.id)
        assertArrayEquals(byteArrayOf(1,2,3,4),reloaded.audio.readBytes())
        assertEquals(4,reloaded.state.getInt("step"))
        assertEquals(mapOf("piano" to stem.canonicalFile),store.decode(reloaded.state.getJSONArray("stems"),"stems"))
        store.save(first.id,"First edited",Uri.fromFile(reloaded.audio),JSONObject().put("step",5)) { false }
        assertEquals(2,store.list().size)
        assertEquals(5,store.load(first.id).state.getInt("step"))
        assertEquals(1,store.load(second.id).state.getInt("step"))
        stem.appendBytes(byteArrayOf(3))
        assertTrue(runCatching { store.decode(reloaded.state.getJSONArray("stems"),"stems") }.isFailure)
    }

    @Test fun lastPresetProjectRoundTripAndPreselection() = scratch { root ->
        val target=InstrumentationRegistry.getInstrumentation().targetContext
        val context=object:ContextWrapper(target) { override fun getFilesDir():File=root }
        val source=File(root,"song.wav").apply { writeBytes(byteArrayOf(1,2,3,4)) }
        val store=ProjectStore(context)
        val a=File(root,"a.sf2");val b=File(root,"b.sf2")
        val presets=listOf(com.musicstudiopro.soundpacks.SoundFontPresets.Preset("Guitar",0,24),
            com.musicstudiopro.soundpacks.SoundFontPresets.Preset("Piano",0,0))
        val memory=com.musicstudiopro.replacement.PresetMemory
        val guitar=com.musicstudiopro.replacement.ReplacementSession.Instrument(a.absolutePath,0,24)
        val piano=com.musicstudiopro.replacement.ReplacementSession.Instrument(b.absolutePath,0,0)
        val first=store.save(null,"First",Uri.fromFile(source),JSONObject().put("lastPreset",memory.encode(guitar))) { false }
        val second=store.save(null,"Second",Uri.fromFile(source),JSONObject().put("lastPreset",memory.encode(piano))) { false }
        val fonts=listOf(a to presets,b to presets)
        val last=memory.decode(store.load(first.id).state.optJSONObject("lastPreset"))
        assertEquals(guitar,last)
        assertEquals(0,memory.rememberedFont(fonts,last));assertEquals(0,memory.checkedIndex(a,presets,last))
        assertEquals(-1,memory.checkedIndex(b,presets,last))
        val other=memory.decode(store.load(second.id).state.optJSONObject("lastPreset"))
        assertEquals(piano,other);assertEquals(1,memory.rememberedFont(fonts,other))
        assertEquals(1,memory.checkedIndex(b,presets,other))
        assertEquals(-1,memory.rememberedFont(listOf(a to presets),other))
        assertEquals(-1,memory.rememberedFont(listOf(b to listOf(presets.first())),other))
        assertNull(memory.decode(JSONObject().optJSONObject("lastPreset")))
        val session=com.musicstudiopro.replacement.ReplacementSession(listOf("guitar","piano"),true)
        assertEquals(1,memory.checkedIndex(b,presets,other))
        assertNull(session.snapshot().first().instrument)
    }

    @Test fun incrementalMidiNeverOverwritesExisting() = scratch { root ->
        val first=File(root,"first.mid");MidiWriter.write(emptyList(),first)
        val other=File(root,"other.mid");MidiWriter.write(emptyList(),other)
        val duplicate=File(root,"duplicate.mid");MidiWriter.write(emptyList(),duplicate)
        val before=first.readBytes()
        val midi=linkedMapOf("piano" to first)
        val stems=mapOf("piano" to File(root,"piano.wav"),"guitar" to File(root,"guitar.wav"))
        assertEquals(listOf("guitar"),ProjectTrackState.newMidiSelection(listOf("piano","guitar"),stems,midi).map { it.first })
        ProjectTrackState.mergeMidi(midi,mapOf("piano" to duplicate,"guitar" to other))
        assertEquals(first,midi["piano"]);assertEquals(other,midi["guitar"])
        assertArrayEquals(before,first.readBytes())
    }

    @Test fun excludedOriginalTrackDoesNotReachRenderedMix() = scratch { root ->
        val target=InstrumentationRegistry.getInstrumentation().targetContext
        val context=object:ContextWrapper(target) { override fun getCacheDir():File=root }
        fun wav(name:String,sample:Int):File {
            val pcm=File(root,"$name.pcm").apply { writeBytes(java.nio.ByteBuffer.allocate(4)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN).putShort(sample.toShort()).putShort(sample.toShort()).array()) }
            return FullTrackRenderer(File(root,"$name-mix")).render(listOf(PcmMixRenderer.Track(pcm)),44100,1)
        }
        val piano=wav("piano",1000);val guitar=wav("guitar",2000)
        val tracks=mapOf("piano" to piano,"guitar" to guitar)
        val original=guitar.readBytes()
        val result=ReplacementMixEngine(context).render(ProjectTrackState.includedTracks(tracks,setOf("piano")),emptyMap(),1)
        assertEquals(1000,java.nio.ByteBuffer.wrap(result.readBytes()).order(java.nio.ByteOrder.LITTLE_ENDIAN).getShort(44).toInt())
        assertArrayEquals(original,guitar.readBytes())
    }
}
