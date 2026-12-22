package com.musicstudiopro

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.musicstudiopro.sfz.*
import com.musicstudiopro.soundpacks.FavoritePresetStore
import com.musicstudiopro.replacement.AlignedWav
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class SfzDrumFavoriteRuntimeTest {
    @Test fun favoritesPersistAndDoNotAlias(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val one=File(context.filesDir,"favorite-fixture-"+UUID.randomUUID()+".sf2")
        val two=File(context.filesDir,"favorite-fixture-"+UUID.randomUUID()+".sf2")
        val a=FavoritePresetStore.key(one,0,10,"Preset")
        val b=FavoritePresetStore.key(two,0,10,"Preset")
        val c=FavoritePresetStore.key(one,1,10,"Preset")
        assertNotEquals(a,b);assertNotEquals(a,c)
        val store=FavoritePresetStore(context)
        try{
            assertTrue(a in store.toggle(a))
            assertTrue(a in FavoritePresetStore(context).keys())
            assertFalse(b in store.keys());assertFalse(c in store.keys())
            assertFalse(a in store.toggle(a))
            assertFalse(a in FavoritePresetStore(context).keys())
        }finally{store.removed(one);store.removed(two)}
    }
    @Test fun egmdModelRunsInAndroidOrt(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val model=BundledAssetCache.get(context,"models/oaf_drums.onnx",File(context.cacheDir,"egmd-runtime-test.onnx")){false}
        val env=ai.onnxruntime.OrtEnvironment.getEnvironment()
        ai.onnxruntime.OrtSession.SessionOptions().use { opts->
            env.createSession(model.absolutePath,opts).use { session->
                val wave=FloatArray(44100){i->if(i in 11025..11300)(0.25*kotlin.math.sin(i*0.27)).toFloat() else 0f}
                ai.onnxruntime.OnnxTensor.createTensor(env,java.nio.FloatBuffer.wrap(wave),longArrayOf(1,44100)).use { input->
                    session.run(mapOf("waveform" to input)).use { result->
                        for(name in listOf("onset_probs","velocity")){
                            val batch=result.get(name).get().value as Array<*>
                            assertEquals(1,batch.size)
                            val rows=batch[0] as Array<*>
                            assertEquals(101,rows.size)
                            for(row in rows){val values=row as FloatArray;assertEquals(8,values.size);assertTrue(values.all{it.isFinite()})}
                        }
                    }
                }
            }
        }
    }
    @Test fun knownDrumKitNoteMappingPreservesTiming(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val rock=DrumKitMappings.defaultsForDigest("410e17d984b52ab9323b103324ea99e8021cc7631469d81b772ff6d1c4c0f93b")
        val edm=DrumKitMappings.defaultsForDigest("4128b1ba608227afcdfc5e1f9c5e965c1e419d929fa6b0977b12cddb30cc40f5")
        val gm=DrumKitMappings.defaultsForDigest("other")
        val input=listOf(DrumMidi.Event(1234,36,72,true),DrumMidi.Event(1900,36,0,false),
            DrumMidi.Event(2345,38,91,true),DrumMidi.Event(3000,38,0,false))
        val mapped=rock.render(input)
        assertEquals(listOf(48,48,50,50),mapped.map{it.note})
        assertEquals(input.map{Triple(it.frame,it.velocity,it.on)},mapped.map{Triple(it.frame,it.velocity,it.on)})
        assertEquals(input,gm.render(input))
        assertTrue(runCatching{rock.render(listOf(DrumMidi.Event(0,75,100,true)))}.isFailure)
        assertEquals(66,edm.render(listOf(DrumMidi.Event(0,75,100,true))).single().note)
        val file=File(context.cacheDir,"mapping-"+UUID.randomUUID()+".sfz")
        try{
            file.writeText("<region> key=48 sample=Kick.wav")
            val custom=gm.keys.toMutableMap().apply{put(36,48)}
            DrumKitMappings.save(context,file,custom)
            assertEquals(48,DrumKitMappings.resolve(context,file).render(input).first().note)
            DrumKitMappings.reset(context,file)
            assertEquals(36,DrumKitMappings.resolve(context,file).render(input).first().note)
        }finally{DrumKitMappings.reset(context,file);file.delete()}
    }
    @Test fun sfzMacroIncludesAndPathSafety(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val pack=File(context.cacheDir,"macro-fixture-"+UUID.randomUUID())
        val presets=File(pack,"Programs");val data=File(pack,"Data");val samples=File(pack,"Samples")
        assertTrue(presets.mkdirs());assertTrue(data.mkdirs());assertTrue(samples.mkdirs())
        val main=File(presets,"Kit.sfz")
        try{
            File(samples,"Kick.wav").writeBytes(byteArrayOf(1,2,3))
            val keys=File(data,"keys.txt")
            val regions=File(data,"regions.txt")
            val dollar='$'
            keys.writeText("#define ${dollar}base ../Samples\n#define ${dollar}K 48\n")
            regions.writeText("<region> key=${dollar}K sample=${dollar}base/Kick.wav\n")
            main.writeText("#include \"../Data/keys.txt\" #include \"../Data/regions.txt\"\n#include \"../Data/regions.txt\"\n")
            val expanded=SfzDefinitionCompiler.compile(pack,main)
            assertEquals(2,expanded.lineSequence().count{it=="<region>"})
            assertEquals(2,expanded.lineSequence().count{it=="key=48"})
            assertEquals(2,expanded.lineSequence().count{it=="sample=../Samples/Kick.wav"})
            assertFalse(expanded.contains(dollar));assertFalse(expanded.contains("#include"))
            keys.writeText("#define ${dollar}base ../../escape\n#define ${dollar}K 48\n")
            assertTrue(runCatching{SfzDefinitionCompiler.compile(pack,main)}.isFailure)
            keys.writeText("#define ${dollar}base ${dollar}base\n#define ${dollar}K 48\n")
            assertTrue(runCatching{SfzDefinitionCompiler.compile(pack,main)}.isFailure)
            main.writeText("#include \"Kit.sfz\"")
            assertTrue(runCatching{SfzDefinitionCompiler.compile(pack,main)}.isFailure)
        }finally{pack.deleteRecursively()}
    }
    @Test fun nativeSfizzMidiTimingAndZipSafety(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val dir=File(context.cacheDir,"sfz-test-"+UUID.randomUUID());assertTrue(dir.mkdir())
        val store=SfzPackStore(context)
        var pack:File?=null
        try{
            val samples=2205
            val raw=ByteBuffer.allocate(44+samples*2).order(ByteOrder.LITTLE_ENDIAN)
            fun text(s:String){raw.put(s.toByteArray(Charsets.US_ASCII))}
            text("RIFF");raw.putInt(36+samples*2);text("WAVEfmt ");raw.putInt(16)
            raw.putShort(1);raw.putShort(1);raw.putInt(44100);raw.putInt(88200);raw.putShort(2);raw.putShort(16)
            text("data");raw.putInt(samples*2)
            for(i in 0 until samples)raw.putShort((4000*kotlin.math.sin(i*0.13)*kotlin.math.exp(-i/1000.0)).toInt().toShort())
            fun zip(entries:Map<String,ByteArray>):ByteArray {
                val bytes=ByteArrayOutputStream()
                ZipOutputStream(bytes).use {z->for((path,value) in entries){z.putNextEntry(ZipEntry(path));z.write(value);z.closeEntry()}}
                return bytes.toByteArray()
            }
            val before=store.installed().size
            assertTrue(runCatching{store.importZip(zip(mapOf("../escape.sfz" to byteArrayOf(1))).inputStream(),"unsafe")}.isFailure)
            assertEquals(before,store.installed().size)
            val label="Runtime kit "+UUID.randomUUID()
            val dollar='$'
            val sfz="#include \"Data/keys.txt\" #include \"Data/regions.txt\"\n"
            val keys="#define ${dollar}dir Samples\n#define ${dollar}k 36\n"
            val regions="<control>\n<region> key=${dollar}k sample=${dollar}dir/Kick.wav loop_mode=one_shot amp_veltrack=100\n<region> key=48 sample=${dollar}dir/Kick.wav loop_mode=one_shot amp_veltrack=100\n"
            assertEquals(1,store.importZip(zip(mapOf("Kit.sfz" to sfz.toByteArray(),"Data/keys.txt" to keys.toByteArray(),"Data/regions.txt" to regions.toByteArray(),"Samples/Kick.wav" to raw.array())).inputStream(),label))
            val preset=store.installed().single {it.pack.name.startsWith(label)};pack=preset.pack
            val file=store.validate(preset)
            assertTrue(SfizzEngine.available)
            assertTrue(SfizzEngine.inspect(file)>0)
            val midi=File(dir,"drums.mid")
            val frames=44100L
            DrumMidi.write(listOf(DrumMidi.Hit(0.123,36,45),DrumMidi.Hit(0.643,36,110)),midi,frames)
            val events=DrumMidi.read(midi,frames)
            val hits=events.filter{it.on}
            assertEquals(listOf(45,110),hits.map{it.velocity})
            assertTrue(kotlin.math.abs(hits.first().frame-5424)<25)
            val wave=File(dir,"render.wav")
            SfizzEngine.render(file,events,frames,wave)
            assertTrue(AlignedWav.valid(wave,44100,frames))
            val b=ByteBuffer.wrap(wave.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            fun peak(from:Int,to:Int):Int=(from until to).maxOf {i->maxOf(kotlin.math.abs(b.getShort(44+i*4).toInt()),kotlin.math.abs(b.getShort(46+i*4).toInt()))}
            assertEquals(0,peak(0,5000))
            assertTrue(peak(5400,8000)>0)
            assertTrue(peak(28300,31000)>peak(5400,8000))
            val mapped=DrumKitMappings.defaultsForDigest("410e17d984b52ab9323b103324ea99e8021cc7631469d81b772ff6d1c4c0f93b").render(events)
            val mappedWave=File(dir,"mapped.wav")
            SfizzEngine.render(file,mapped,frames,mappedWave)
            assertTrue(AlignedWav.valid(mappedWave,44100,frames))
            assertArrayEquals(wave.readBytes(),mappedWave.readBytes())
            val unsupported=File(dir,"unmapped.wav")
            assertTrue(runCatching{SfizzEngine.render(file,listOf(DrumMidi.Event(0,49,90,true)),frames,unsupported)}.isFailure)
            assertFalse(unsupported.exists())
            val cancel=File(dir,"cancel.wav")
            assertTrue(runCatching{SfizzEngine.render(file,events,frames,cancel){true}}.isFailure)
            assertFalse(cancel.exists())
        }finally{pack?.deleteRecursively();dir.deleteRecursively()}
    }
}
