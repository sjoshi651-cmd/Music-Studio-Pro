package com.musicstudiopro

import android.content.ContextWrapper
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.musicstudiopro.portable.PortableProjectArchive
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class PortableProjectStoreRuntimeTest {
    @Test fun originalAudioArchiveRoundTripAndConflictProtection() {
        val target=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(target.cacheDir,"portable-store-"+UUID.randomUUID()).canonicalFile
        check(root.mkdirs())
        try {
            fun store(name:String):ProjectStore {
                val dir=File(root,name);check(dir.mkdir())
                return ProjectStore(object:ContextWrapper(target){override fun getFilesDir():File=dir})
            }
            val a=store("source")
            val b=store("destination")
            val frames=44100
            val wave=ByteBuffer.allocate(44+frames*4).order(ByteOrder.LITTLE_ENDIAN)
            fun label(s:String){wave.put(s.toByteArray(Charsets.US_ASCII))}
            label("RIFF");wave.putInt(36+frames*4);label("WAVE");label("fmt ")
            wave.putInt(16);wave.putShort(1.toShort());wave.putShort(2.toShort())
            wave.putInt(44100);wave.putInt(176400);wave.putShort(4.toShort());wave.putShort(16.toShort())
            label("data");wave.putInt(frames*4)
            repeat(frames*2){wave.putShort(500.toShort())}
            val bytes=wave.array()
            val audio=File(root,"original.wav").apply{writeBytes(bytes)}
            val state=JSONObject().put("sourceName","original.wav").put("bpm",120).put("key","C major")
            for(k in listOf("hits","choices","midi","models","instruments","playbackSelection","midiSelection","included","midiGroup"))state.put(k,JSONArray())
            val saved=a.save(null,"Portable runtime fixture",Uri.fromFile(audio),state){false}
            val snapshot=File(root,"snapshot")
            val staged=a.stagePortable(saved.id,snapshot)
            staged.verifyAssets(snapshot)
            val archive=File(root,"project.msproject")
            PortableProjectArchive.write(snapshot,archive)
            val restored=File(root,"restored")
            PortableProjectArchive.read(archive,restored)
            val loaded=b.importPortable(restored,cloudOwner="fixture-account")
            assertEquals(saved.id,loaded.id)
            assertArrayEquals(bytes,loaded.audio.readBytes())
            assertEquals("Portable runtime fixture",loaded.state.getString("name"))
            assertEquals("original.wav",loaded.state.getString("sourceName"))
            assertEquals("fixture-account",File(loaded.audio.parentFile,"cloud-owner").readText())
            assertTrue(runCatching{b.importPortable(restored)}.isFailure)
            assertEquals(1,b.list().size)
            assertArrayEquals(bytes,b.load(saved.id).audio.readBytes())
            assertArrayEquals(bytes,a.load(saved.id).audio.readBytes())
            val copy=b.importPortable(restored,cloudOwner="fixture-account",copyAsNew=true)
            assertNotEquals(saved.id,copy.id)
            assertEquals("Portable runtime fixture (cloud copy)",copy.state.getString("name"))
            assertNotEquals(loaded.state.getString("session"),copy.state.getString("session"))
            assertArrayEquals(bytes,copy.audio.readBytes())
            assertEquals("fixture-account",File(copy.audio.parentFile,"cloud-owner").readText())
            assertEquals(2,b.list().size)
            assertEquals("Portable runtime fixture",b.load(saved.id).state.getString("name"))
            assertArrayEquals(bytes,b.load(saved.id).audio.readBytes())
            assertTrue(runCatching{b.importPortable(restored,copyAsNew=true,cancelled={true})}.isFailure)
            assertEquals(2,b.list().size)
            val c=store("cancelled")
            assertTrue(runCatching{c.importPortable(restored,cancelled={true})}.isFailure)
            assertTrue(c.list().isEmpty())
            assertArrayEquals(bytes,a.load(saved.id).audio.readBytes())
        }finally{root.deleteRecursively()}
    }
}
