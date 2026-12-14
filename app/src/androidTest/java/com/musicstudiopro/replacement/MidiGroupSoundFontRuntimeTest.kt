package com.musicstudiopro.replacement

import android.media.MediaPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.musicstudiopro.BasicPitchEngine
import com.musicstudiopro.MidiWriter
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

@RunWith(AndroidJUnit4::class)
class MidiGroupSoundFontRuntimeTest {
    @Test fun realSoundFontMixedStatusGroupRenderAndSeek() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val root = java.nio.file.Files.createTempDirectory(ctx.cacheDir.toPath(),"real-midi-group-").toFile()
        val rate = 44100
        val frames = rate * 6L
        var player: MediaPlayer? = null
        try {
            val sf = File(root,"GeneralUser-GS.sf2")
            ctx.assets.open("soundfonts/GeneralUser-GS.sf2").use { input ->
                sf.outputStream().use { input.copyTo(it) }
            }
            val synth = InstrumentSynthesis(ctx)
            val presets = synth.presets(sf)
            val catalog=com.musicstudiopro.soundpacks.PresetBrowserCatalog
            val indexed=catalog.entries(listOf(sf to presets))
            assertTrue(catalog.filter(indexed,"piano").any { it.preset.program==0 && it.preset.bank==0 })
            assertTrue(catalog.filter(indexed,"",category="Violin").any { it.preset.program==40 && it.preset.bank==0 })
            val piano = InstrumentSynthesis.Choice(sf,presets.first { it.bank==0 && it.program==0 })
            val violin = InstrumentSynthesis.Choice(sf,presets.first { it.bank==0 && it.program==40 })
            val ids = listOf("original","confirmed","pending","excluded")
            // Original signal is intentionally quiet. Replacement sources are silent,
            // so output energy in each note window proves actual SF2 synthesis.
            fun source(id:String,value:Int):File {
                val pcm = File(root,"$id.pcm")
                val bytes = ByteBuffer.allocate((frames*4).toInt()).order(ByteOrder.LITTLE_ENDIAN)
                repeat(frames.toInt()) { bytes.putShort(value.toShort()); bytes.putShort(value.toShort()) }
                pcm.writeBytes(bytes.array())
                return FullTrackRenderer(File(root,"source-$id")).render(listOf(PcmMixRenderer.Track(pcm)),rate,frames)
            }
            val originals=ids.associateWith { source(it,if(it=="original") 120 else if(it=="excluded") 12000 else 0) }
            fun midi(id:String,start:Double,pitch:Int):File=File(root,"$id.mid").also {
                MidiWriter.write(listOf(BasicPitchEngine.Note(start,start+0.7,pitch,100,emptyList())),it)
                assertTrue(MidiWriter.isComplete(it))
            }
            val midis=mapOf("confirmed" to midi("confirmed",0.2,60),"pending" to midi("pending",3.2,72))
            val confirmed=ReplacementSession.Instrument(sf.absolutePath,0,0)
            val pending=ReplacementSession.Instrument(sf.absolutePath,0,40)
            val session=ReplacementSession(ids,true)
            val engine=ReplacementMixEngine(ctx)
            val choices=mapOf(confirmed to piano,pending to violin)
            fun replacements(selected:Map<String,ReplacementSession.Instrument?>)=selected.mapNotNull { (id,instrument) ->
                instrument?.let { id to ReplacementMixEngine.Replacement(midis.getValue(id),choices.getValue(it)) }
            }.toMap()
            session.select("confirmed",confirmed)
            val single=session.groupSelection(setOf("confirmed"))
            val confirmedAudio=engine.render(originals.filterKeys { it in single },replacements(single),frames)
            assertTrue(AlignedWav.valid(confirmedAudio,rate,frames))
            assertTrue(session.previewRendered(session.previewTicket("confirmed")))
            session.confirm("confirmed")
            session.select("pending",pending)
            val before=session.snapshot()
            val chosen=session.groupSelection(setOf("original","confirmed","pending"))
            assertEquals(setOf("original","confirmed","pending"),chosen.keys)
            val group=engine.render(originals.filterKeys { it in chosen },replacements(chosen),frames)
            assertTrue(AlignedWav.valid(group,rate,frames))
            fun rms(file:File,start:Double,end:Double):Double {
                val n=((end-start)*rate).toInt()
                val data=ByteArray(n*4)
                RandomAccessFile(file,"r").use { it.seek(44L+(start*rate).toLong()*4);it.readFully(data) }
                val b=ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
                var sum=0.0
                repeat(n*2) { val v=b.short.toDouble();sum+=v*v }
                return sqrt(sum/(n*2))
            }
            assertTrue("confirmed piano must be audible",rms(group,0.3,0.8)>180.0)
            assertTrue("unconfirmed violin must be audible",rms(group,3.3,3.8)>180.0)
            val originalOnly=engine.render(mapOf("original" to originals.getValue("original")),emptyMap(),frames)
            assertEquals(120.0,rms(originalOnly,3.3,3.8),0.01)
            assertTrue("excluded loud track must not reach group",rms(group,0.0,0.1)<1000.0)
            assertEquals(before,session.snapshot())
            assertFalse(session.readyForFinalMix())
            assertTrue(runCatching { session.finalSelection() }.isFailure)
            lateinit var p:MediaPlayer
            inst.runOnMainSync {
                p=MediaPlayer();player=p
                p.setDataSource(group.absolutePath);p.prepare();p.setVolume(0f,0f)
                p.start()
            }
            fun seek(ms:Int,playing:Boolean) {
                val done=CountDownLatch(1)
                inst.runOnMainSync {
                    p.setOnSeekCompleteListener { done.countDown() }
                    p.seekTo(ms.toLong(),MediaPlayer.SEEK_CLOSEST)
                }
                assertTrue(done.await(8,TimeUnit.SECONDS))
                inst.runOnMainSync {
                    assertEquals(playing,p.isPlaying)
                    assertTrue(kotlin.math.abs(p.currentPosition-ms)<=300)
                }
            }
            seek(3400,true);seek(400,true)
            inst.runOnMainSync {p.pause()}
            seek(3500,false)
            inst.runOnMainSync {p.start()}
            seek(500,true)
            assertEquals(before,session.snapshot())
        } finally {
            inst.runOnMainSync {player?.release()}
            root.deleteRecursively()
        }
    }
}
