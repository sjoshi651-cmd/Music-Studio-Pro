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
    @Test fun individualVolumeRenderAndExportConsistency(){
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(ctx.cacheDir,"volume-fixture-"+UUID.randomUUID())
        check(root.mkdirs())
        try{
            val frames=4410
            fun wav(name:String,value:Int):File{
                val raw=ByteBuffer.allocate(frames*4).order(ByteOrder.LITTLE_ENDIAN)
                repeat(frames*2){raw.putShort(value.toShort())}
                val pcm=File(root,"$name.pcm").apply{writeBytes(raw.array())}
                val result=File(root,"$name.wav")
                com.musicstudiopro.replacement.PcmMixRenderer.render(listOf(com.musicstudiopro.replacement.PcmMixRenderer.Track(pcm)),result,44100,frames.toLong())
                return result
            }
            val a=wav("bass",1000);val b=wav("piano",2000)
            val originals=mapOf("bass" to a,"piano" to b);val bytes=a.readBytes()
            val engine=com.musicstudiopro.replacement.ReplacementMixEngine(ctx)
            fun render(gains:Map<String,Int>)=engine.renderWithVolumes(originals,emptyMap(),frames.toLong(),gains)
            fun sample(f:File)=ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN).getShort(44).toInt()
            val group=render(mapOf("bass" to 150,"piano" to 50))
            val preview=render(mapOf("bass" to 150,"piano" to 50))
            assertEquals(group.canonicalPath,preview.canonicalPath)
            assertArrayEquals(group.readBytes(),preview.readBytes())
            val exported=File(root,"exported.wav");preview.copyTo(exported)
            val scale=minOf(1.0,29203.0/(3000*4.0))
            assertEquals(kotlin.math.round(2500*scale).toInt(),sample(exported))
            assertEquals(kotlin.math.round(3000*scale).toInt(),sample(render(emptyMap())))
            assertEquals(0,sample(render(mapOf("bass" to 0,"piano" to 0))))
            assertEquals(kotlin.math.round(4000*scale).toInt(),sample(render(mapOf("bass" to 200,"piano" to 100))))
            assertNotEquals(group.canonicalPath,render(mapOf("bass" to 0,"piano" to 100)).canonicalPath)
            assertArrayEquals(bytes,a.readBytes())
        }finally{root.deleteRecursively()}
    }
    @Test fun loudGroupFaderBoostAndFinalExport(){
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(ctx.cacheDir,"loud-volume-fixture-"+UUID.randomUUID())
        check(root.mkdirs())
        try{
            val frames=4410L
            fun wav(name:String,sample:Int):File{
                val raw=ByteBuffer.allocate((frames*4).toInt()).order(ByteOrder.LITTLE_ENDIAN)
                repeat((frames*2).toInt()){raw.putShort(sample.toShort())}
                val pcm=File(root,"$name.pcm").apply{writeBytes(raw.array())}
                return File(root,"$name.wav").also{
                    com.musicstudiopro.replacement.PcmMixRenderer.render(
                        listOf(com.musicstudiopro.replacement.PcmMixRenderer.Track(pcm)),it,44100,frames)
                }
            }
            val source=wav("piano",26000);val unchanged=source.readBytes()
            val engine=com.musicstudiopro.replacement.ReplacementMixEngine(ctx)
            val solo=mapOf("piano" to source)
            fun render(v:Int)=engine.renderWithVolumes(solo,emptyMap(),frames,mapOf("piano" to v))
            fun sample(f:File)=ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN).getShort(44).toInt()
            val group100=render(100);val group150=render(150);val group200=render(200)
            val a=sample(group100);val b=sample(group150);val c=sample(group200)
            assertTrue(a>0&&b>a&&c>b)
            assertTrue(kotlin.math.abs(2*b-3*a)<=3)
            assertTrue(kotlin.math.abs(c-2*a)<=2)
            // v1.2.8 retains the +12 dB fixed headroom. Compare against
            // ideal sample math with only one PCM LSB of allowed rounding
            // error (not a gain tolerance). 2x lands on 14601.5 exactly;
            // the floating-point scale product may be just below that tie.
            fun expectPcm(linear:Double,actual:Int){
                val ideal=29203.0*linear/4.0
                assertTrue("Expected PCM $ideal, got $actual",kotlin.math.abs(actual-ideal)<=0.500001)
            }
            expectPcm(1.0,a);expectPcm(1.5,b);expectPcm(2.0,c)
            val fader=com.musicstudiopro.portable.VolumeFader
            fun dbRender(gain:Int)=engine.renderWithFaderGains(solo,emptyMap(),frames,mapOf("piano" to gain))
            val maxSample=sample(dbRender(fader.MAX_GAIN))
            expectPcm(fader.linear(fader.MAX_GAIN).toDouble(),maxSample)
            assertTrue(maxSample>c&&maxSample<=29203)
            expectPcm(fader.linear(fader.MIN_GAIN).toDouble(),sample(dbRender(fader.MIN_GAIN)))
            assertEquals(0,sample(dbRender(0)))
            assertEquals(0,sample(render(0)))
            val legacy=engine.render(solo,emptyMap(),frames)
            assertEquals(26000,sample(legacy))
            assertNotEquals(legacy.canonicalPath,group100.canonicalPath)
            val updated=render(150)
            val exported=File(root,"final.wav");updated.copyTo(exported)
            assertArrayEquals(group150.readBytes(),exported.readBytes())
            assertEquals(b,sample(exported))
            val other=wav("bass",-18000)
            val selected=mapOf("piano" to source,"bass" to other)
            fun pair(piano:Int,bass:Int)=engine.renderWithVolumes(selected,emptyMap(),frames,mapOf("piano" to piano,"bass" to bass))
            assertEquals(a,sample(pair(100,0)))
            assertEquals(c,sample(pair(200,0)))
            assertTrue(kotlin.math.abs(2*(sample(pair(150,100))-sample(pair(100,100)))-a)<=4)
            assertArrayEquals(unchanged,source.readBytes())
            assertTrue(com.musicstudiopro.replacement.AlignedWav.valid(exported,44100,frames))
        }finally{root.deleteRecursively()}
    }
    @Test fun nativeSfzSnareLevelMatchWithGuitarFaders(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(context.cacheDir,"sfz-faders-"+UUID.randomUUID())
        check(root.mkdirs())
        try{
            // Non-musical, one-transient native sampler fixture with a very
            // quiet mic region, representative of quiet multi-mic kits.
            rhythmFixture(File(root,"sample.wav"),4096,listOf(0 to 24000))
            val sfz=File(root,"snare.sfz").apply{
                writeText("<region> key=38 sample=sample.wav loop_mode=one_shot volume=-24")
            }
            val frames=44100
            val wet=File(root,"native-snare.wav")
            SfizzEngine.render(sfz,listOf(DrumMidi.Event(11025,38,100,true),
                DrumMidi.Event(15435,38,0,false)),frames.toLong(),wet)
            val wetBytes=wet.readBytes();val b=ByteBuffer.wrap(wetBytes).order(ByteOrder.LITTLE_ENDIAN)
            val at=(11025 until 16000).maxByOrNull{kotlin.math.abs(b.getShort(44+it*4).toInt())}!!
            val wetSample=b.getShort(44+at*4).toInt()
            val peak=(0 until frames*2).maxOf{kotlin.math.abs(b.getShort(44+it*2).toInt())}
            assertTrue(peak>0)
            val factor=minOf(12,24000/peak)
            assertTrue("Expected a quiet native SFZ region: peak=$peak",factor>=4)
            val dryBytes=wetBytes.copyOf();val dry=ByteBuffer.wrap(dryBytes).order(ByteOrder.LITTLE_ENDIAN)
            for(i in 0 until frames*2){val offset=44+i*2;dry.putShort(offset,(b.getShort(offset).toInt()*factor).toShort())}
            val snare=File(root,"original-snare.wav").apply{writeBytes(dryBytes)}
            val guitar=File(root,"guitar.wav")
            rhythmFixture(guitar,frames,listOf(1000 to 12000))
            val kick=File(root,"kick.wav");rhythmFixture(kick,frames,emptyList())
            val residual=File(root,"residual.wav");rhythmFixture(residual,frames,emptyList())
            val routes=DrumStemRouting(mapOf("guitar" to guitar,"snare" to snare,"kick" to kick,"drums_residual" to residual),null)
            val selected=routes.route(false,setOf("guitar","snare"),mapOf("snare" to wet))
            assertEquals(wet,selected.getValue("snare"))
            val refs=mapOf("snare" to snare)
            val trim=com.musicstudiopro.replacement.ReplacementLevelMatch.trimWav(snare,wet,frames.toLong())
            assertEquals(factor.toFloat(),trim,0.001f)
            val engine=com.musicstudiopro.replacement.ReplacementMixEngine(context)
            fun render(g:Int,s:Int,match:Boolean=true):File{
                val gain=mapOf("guitar" to g,"snare" to s)
                return if(match)engine.renderWithSfzVolumes(selected,emptyMap(),frames.toLong(),gain,refs)
                    else engine.renderWithVolumes(selected,emptyMap(),frames.toLong(),gain)
            }
            fun sample(file:File,frame:Int)=ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).getShort(44+frame*4).toInt()
            val both100=render(100,100)
            val mixed=render(33,200)
            val g100=sample(both100,1000);val g33=sample(mixed,1000)
            val s100=sample(both100,at);val s200=sample(mixed,at)
            assertTrue(g100>0&&g33>0&&g33<g100)
            assertTrue(kotlin.math.abs(g33-g100*0.33)<=2)
            assertTrue(kotlin.math.abs(s100)>0&&kotlin.math.abs(s200)>kotlin.math.abs(s100))
            assertTrue(kotlin.math.abs(s200-2*s100)<=2)
            assertTrue(kotlin.math.abs(s200)>kotlin.math.abs(sample(render(33,200,false),at)))
            assertEquals(0,sample(render(33,0),at))
            assertEquals(0,sample(render(0,200),1000))
            assertEquals(kotlin.math.sign(wetSample.toFloat()),kotlin.math.sign(s200.toFloat()),0f)
            val finalPreview=render(33,200)
            val exported=File(root,"final.wav");finalPreview.copyTo(exported)
            assertArrayEquals(mixed.readBytes(),exported.readBytes())
            val fader=com.musicstudiopro.portable.VolumeFader
            fun dbGain(db:Int)=fader.at(fader.UNITY_PROGRESS+db*fader.STEPS_PER_DB)
            fun dbRender(guitarDb:Int,snareDb:Int)=engine.renderWithFaderGains(selected,emptyMap(),frames.toLong(),
                mapOf("guitar" to dbGain(guitarDb),"snare" to dbGain(snareDb)),refs)
            val dbUnity=dbRender(0,0);val dbUpdated=dbRender(-6,12)
            val g0=sample(dbUnity,1000);val gDown=sample(dbUpdated,1000)
            val s0=sample(dbUnity,at);val sUp=sample(dbUpdated,at)
            assertTrue(kotlin.math.abs(gDown-g0*Math.pow(10.0,-6.0/20))<=2)
            assertTrue(kotlin.math.abs(sUp-s0*Math.pow(10.0,12.0/20))<=4)
            assertTrue(kotlin.math.abs(sUp)>kotlin.math.abs(s0))
            assertTrue(AlignedWav.valid(exported,44100,frames.toLong()))
            assertArrayEquals(wetBytes,wet.readBytes())
            assertArrayEquals(dryBytes,snare.readBytes())
            // Residual mixes may contain unchanged original regions: do
            // not automatically trim the entire composite at unity.
            val residualOnly=mapOf("drums_residual" to wet)
            val residualMatched=engine.renderWithSfzVolumes(residualOnly,emptyMap(),frames.toLong(),mapOf("drums_residual" to 100),mapOf("drums_residual" to snare))
            val residualPlain=engine.renderWithVolumes(residualOnly,emptyMap(),frames.toLong(),mapOf("drums_residual" to 100))
            assertArrayEquals(residualPlain.readBytes(),residualMatched.readBytes())
        }finally{root.deleteRecursively()}
    }
    @Test fun decibelFaderGainAndExportConsistency(){
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val dir=File(ctx.cacheDir,"db-gain-"+UUID.randomUUID());check(dir.mkdir())
        val fader=com.musicstudiopro.portable.VolumeFader
        try{
            val frames=22050
            val source=File(dir,"source.wav")
            rhythmFixture(source,frames,listOf(5000 to 24000))
            val originalBytes=source.readBytes()
            val sources=mapOf("guitar" to source)
            val engine=com.musicstudiopro.replacement.ReplacementMixEngine(ctx)
            fun gain(db:Int)=fader.at(fader.UNITY_PROGRESS+db*fader.STEPS_PER_DB)
            fun render(gain:Int)=engine.renderWithFaderGains(sources,emptyMap(),frames.toLong(),mapOf("guitar" to gain))
            fun sample(file:File)=ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).getShort(44+5000*4).toInt()
            val minus6=sample(render(gain(-6)))
            val unity=sample(render(gain(0)))
            val plus6=sample(render(gain(6)))
            val plus12File=render(gain(12));val plus12=sample(plus12File)
            assertEquals(0,sample(render(0)))
            assertTrue(minus6<unity&&unity<plus6&&plus6<plus12&&plus12<=29203)
            assertTrue(kotlin.math.abs(minus6-unity*Math.pow(10.0,-6.0/20))<=2)
            assertTrue(kotlin.math.abs(plus12-unity*Math.pow(10.0,12.0/20))<=4)
            // This backport deliberately keeps v1.2.8's maximum +12 dB.
            assertEquals(12,fader.MAX_DB)
            assertEquals(-60,fader.MIN_DB)
            assertEquals(fader.MAX_GAIN,gain(12))
            assertEquals(fader.MIN_GAIN,gain(-60))
            assertEquals("+12.0 dB",fader.label(fader.MAX_GAIN))
            assertTrue("Out-of-range gain must be rejected",runCatching{gain(24)}.isFailure)
            assertTrue("Minimum non-muted gain must be quiet",sample(render(gain(-60))) in 1 until minus6)
            val preview=render(gain(12))
            val exported=File(dir,"final.wav");preview.copyTo(exported)
            assertArrayEquals(plus12File.readBytes(),exported.readBytes())
            assertArrayEquals(source.readBytes(),originalBytes)
            assertTrue(AlignedWav.valid(exported,44100,frames.toLong()))
        }finally{dir.deleteRecursively()}
    }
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
    private fun rhythmFixture(file:File,frames:Int,impulses:List<Pair<Int,Int>>){
        val buffer=ByteBuffer.allocate(44+frames*4).order(ByteOrder.LITTLE_ENDIAN)
        fun tag(s:String){buffer.put(s.toByteArray(Charsets.US_ASCII))}
        tag("RIFF");buffer.putInt(36+frames*4);tag("WAVEfmt ");buffer.putInt(16)
        buffer.putShort(1);buffer.putShort(2);buffer.putInt(44100);buffer.putInt(176400)
        buffer.putShort(4);buffer.putShort(16);tag("data");buffer.putInt(frames*4)
        val samples=ShortArray(frames)
        for((at,amplitude) in impulses){
            for(i in 0 until 320){
                if(at+i !in samples.indices)break
                samples[at+i]=(amplitude*kotlin.math.cos(i*0.33)*kotlin.math.exp(-i/65.0)).toInt().toShort()
            }
        }
        for(sample in samples){buffer.putShort(sample);buffer.putShort(sample)}
        file.writeBytes(buffer.array())
    }

    @Test fun originalRhythmAndVariableTempoAlignment(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val dir=File(context.cacheDir,"rhythm-test-"+UUID.randomUUID());assertTrue(dir.mkdir())
        try{
            val frames=44100*24
            // Two different tempi with expressive, non-grid jitter.
            val times=(0 until 23).map{8820+it*22050+(it%3-1)*240}+
                (0 until 17).map{44100*12+8820+it*29400+(it%3-1)*240}
            val original=File(dir,"original.wav")
            rhythmFixture(original,frames,times.map{it to 22000})
            val profile=DrumRhythmAlignment.analyze(original)
            assertEquals(times.size,profile.onsets.size)
            assertTrue(profile.onsets.toList().zip(times).all{(a,b)->kotlin.math.abs(a-b)<221})
            assertEquals(2,profile.tempos.size)
            assertEquals(120.0,profile.tempos[0].bpm,5.0)
            assertEquals(90.0,profile.tempos[1].bpm,5.0)
            val predictions=times.map{at->DrumRhythmAlignment.Prediction(at+530L,36,96,0.9f)}+
                DrumRhythmAlignment.Prediction(times[0]+860L,36,55,0.61f)+
                DrumRhythmAlignment.Prediction(times[0]+530L,38,78,0.88f)
            val hits=DrumRhythmAlignment.refine(predictions,profile)
            assertEquals(times.size+1,hits.size)
            assertEquals(96,hits.first{it.key==36}.velocity)
            val midi=File(dir,"drums.mid")
            DrumMidi.write(hits,midi,frames.toLong(),95.0)
            val read=DrumMidi.read(midi,frames.toLong()).filter{it.on&&it.note==36}
            assertEquals(times.size,read.size)
            assertTrue(read.zip(profile.onsets.toList()).all{(a,b)->kotlin.math.abs(a.frame-b)<20})
            val same=DrumRhythmAlignment.compare(profile,profile,95.0)
            assertTrue(same.passed);assertEquals(2,same.matchedWindows)
            assertEquals(0.0,requireNotNull(same.p90ms),0.001)
            val shifted=File(dir,"shifted.wav")
            rhythmFixture(shifted,frames,times.map{it+3300 to 22000})
            assertFalse(DrumRhythmAlignment.compare(profile,DrumRhythmAlignment.analyze(shifted),95.0).passed)
            // Keep two real closely spaced hits and different simultaneous instruments.
            val flams=DrumRhythmAlignment.Profile(44100,longArrayOf(5000,6250),emptyList())
            val separate=DrumRhythmAlignment.refine(listOf(
                DrumRhythmAlignment.Prediction(5200,38,80,0.91f),
                DrumRhythmAlignment.Prediction(6450,38,65,0.9f),
                DrumRhythmAlignment.Prediction(5200,42,77,0.9f)),flams)
            assertEquals(3,separate.size)
            assertEquals(listOf(80,65),separate.filter{it.key==38}.map{it.velocity})
            assertTrue(runCatching{DrumRhythmAlignment.analyze(original){true}}.isFailure)
        }finally{dir.deleteRecursively()}
    }

    @Test fun sfizzCompensatesSampleDelayAndRetainsLength(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val dir=File(context.cacheDir,"latency-test-"+UUID.randomUUID());assertTrue(dir.mkdir())
        try{
            // Deliberately different leading silence in the two velocity layers.
            rhythmFixture(File(dir,"soft.wav"),10000,listOf(1764 to 18000))
            rhythmFixture(File(dir,"hard.wav"),10000,listOf(3087 to 24000))
            val preset=File(dir,"delayed.sfz")
            preset.writeText("<region> key=36 lovel=1 hivel=63 sample=soft.wav loop_mode=one_shot\n"+
                "<region> key=36 lovel=64 hivel=127 sample=hard.wav loop_mode=one_shot\n")
            val frames=44100*3
            val times=listOf(0,13230,35280,61740,88200)
            val events=times.flatMapIndexed{i,at->
                listOf(DrumMidi.Event(at.toLong(),36,if(i%2==0)55 else 104,true),
                    DrumMidi.Event(at+4410L,36,0,false))
            }
            val original=File(dir,"original.wav")
            rhythmFixture(original,frames,times.map{it to 22000})
            val raw=File(dir,"raw.wav");val corrected=File(dir,"aligned.wav")
            SfizzEngine.render(preset,events,frames.toLong(),raw)
            SfizzEngine.renderAligned(preset,events,frames.toLong(),corrected,95.0)
            assertTrue(AlignedWav.valid(corrected,44100,frames.toLong()))
            val source=DrumRhythmAlignment.analyze(original)
            val before=DrumRhythmAlignment.analyze(raw)
            val after=DrumRhythmAlignment.analyze(corrected)
            assertTrue(before.onsets.first()>1200)
            assertTrue(after.onsets.first()<441)
            assertFalse(DrumRhythmAlignment.compare(source,before,95.0).passed)
            assertTrue(DrumRhythmAlignment.compare(source,after,95.0).describe(),
                DrumRhythmAlignment.compare(source,after,95.0).passed)
            assertEquals(times.size,after.onsets.size)
            val cancelled=File(dir,"cancelled.wav")
            assertTrue(runCatching{SfizzEngine.renderAligned(preset,events,frames.toLong(),cancelled,95.0){true}}.isFailure)
            assertFalse(cancelled.exists())
        }finally{dir.deleteRecursively()}
    }
    @Test fun drumModesNeverMixParentAndChildren(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val dir=File(context.cacheDir,"drum-route-test-"+UUID.randomUUID());assertTrue(dir.mkdir())
        try{
            val original=File(dir,"drums.wav")
            val parts=listOf("kick","snare","toms","hh","cymbals","drums_residual").associateWith{File(dir,it+".wav")}
            val bass=File(dir,"bass.wav")
            val route=DrumStemRouting(parts+("bass" to bass),original)
            assertTrue(route.split);assertTrue(route.canChooseWhole)
            val kick=File(dir,"rock-kick.wav");val snare=File(dir,"studio-snare.wav")
            val whole=File(dir,"whole-replacement.wav")
            val overrides=mapOf("drums" to whole,"kick" to kick,"snare" to snare)
            val separated=route.route(false,parts.keys+"bass",overrides)
            assertEquals(parts.keys+"bass",separated.keys)
            assertEquals(kick,separated["kick"]);assertEquals(snare,separated["snare"])
            assertEquals(parts["drums_residual"],separated["drums_residual"])
            assertFalse("drums" in separated)
            val complete=route.route(true,setOf("drums","bass"),overrides)
            assertEquals(mapOf("drums" to whole,"bass" to bass),complete)
            assertTrue(runCatching{route.route(true,setOf("drums","kick"),overrides)}.isFailure)
            assertTrue(runCatching{route.route(false,setOf("drums","kick"),overrides)}.isFailure)
            assertEquals(separated,route.route(false,parts.keys+"bass",overrides))
            val selected=(parts.keys+"bass").toMutableSet()
            route.setIncluded(true,selected,"drums",false)
            assertEquals(setOf("bass"),selected)
            route.setIncluded(true,selected,"drums",true)
            assertEquals(parts.keys+"bass",selected)
            assertEquals(setOf("drums","bass"),route.logicalIncluded(true,selected))
            assertFalse("drums" in selected) // virtual parent never serialized
            assertEquals(parts.keys+"bass",route.persistedIncluded(true,setOf("kick","bass")))
            assertEquals(setOf("kick","bass"),route.persistedIncluded(false,setOf("kick","bass")))
            val unsplit=DrumStemRouting(mapOf("drums" to original,"bass" to bass),null)
            assertFalse(unsplit.split)
            assertEquals(whole,unsplit.route(true,setOf("drums"),overrides)["drums"])
            val recovery=DrumStemRouting(parts,null)
            assertFalse(recovery.canChooseWhole)
            assertEquals(parts,recovery.visible(false))
            assertTrue(runCatching{DrumStemRouting(parts+("drums" to original),null)}.isFailure)
        }finally{dir.deleteRecursively()}
    }

    @Test fun isolatedDrumClassesAndResidualKeepOriginalRegions(){
        assertEquals(setOf(36),DrumStemPolicy.notes("kick"))
        assertEquals(setOf(38),DrumStemPolicy.notes("snare"))
        assertEquals(setOf(48),DrumStemPolicy.notes("toms"))
        assertEquals(setOf(42),DrumStemPolicy.notes("hh"))
        assertEquals(setOf(51,53,49),DrumStemPolicy.notes("cymbals"))
        assertEquals(setOf(51,53),DrumStemPolicy.notes("ride"))
        assertEquals(setOf(49),DrumStemPolicy.notes("crash"))
        assertEquals(DrumStemPolicy.allNotes,DrumStemPolicy.notes("drums"))
        assertTrue(DrumStemPolicy.threshold("drums_residual")>DrumStemPolicy.threshold("drums"))
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val dir=File(context.cacheDir,"residual-test-"+UUID.randomUUID());assertTrue(dir.mkdir())
        try{
            val frames=44100*4
            val one=22050;val leaked=66150;val unknown=110250
            val src=File(dir,"residual.wav");val sibling=File(dir,"kick.wav")
            rhythmFixture(src,frames,listOf(one to 18000,leaked to 17000,unknown to 12000))
            rhythmFixture(sibling,frames,listOf(leaked to 20000))
            val sourceBytes=src.readBytes()
            val profile=DrumRhythmAlignment.analyze(src)
            val siblingProfile=DrumRhythmAlignment.analyze(sibling)
            val events=listOf(DrumMidi.Event(one.toLong(),38,85,true),DrumMidi.Event(one+2205L,38,0,false),
                DrumMidi.Event(leaked.toLong(),36,80,true),DrumMidi.Event(leaked+2205L,36,0,false))
            val plan=DrumResidualReplacement.plan(src,profile,events,listOf(siblingProfile))
            assertEquals(1,plan.windows.size)
            assertEquals(one.toLong(),plan.windows.single().hit.frame)
            assertEquals(38,plan.events().first().note)
            val samples=File(dir,"replacement.wav")
            // Stray rendered audio outside the approved edit must not leak in.
            rhythmFixture(samples,frames,listOf(one to 25000,leaked to 24000,unknown to 23000))
            val out=File(dir,"composite.wav")
            DrumResidualReplacement.compose(src,samples,out,plan)
            assertTrue(AlignedWav.valid(out,44100,frames.toLong()))
            assertArrayEquals(sourceBytes,src.readBytes())
            val result=out.readBytes()
            val start=(44+plan.windows.single().start*4).toInt()
            val end=(44+plan.windows.single().end*4).toInt()
            assertArrayEquals(sourceBytes.copyOfRange(0,start),result.copyOfRange(0,start))
            assertArrayEquals(sourceBytes.copyOfRange(end,sourceBytes.size),result.copyOfRange(end,result.size))
            assertFalse(sourceBytes.copyOfRange(start,end).contentEquals(result.copyOfRange(start,end)))
            assertTrue(runCatching{DrumResidualReplacement.plan(src,profile,events.drop(2),listOf(siblingProfile))}.isFailure)
            val cancelled=File(dir,"cancelled.wav")
            assertTrue(runCatching{DrumResidualReplacement.compose(src,samples,cancelled,plan){true}}.isFailure)
            assertFalse(cancelled.exists())
        }finally{dir.deleteRecursively()}
    }
    @Test fun hitTimelineManualDragExactLockAndNativeRender(){
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val context=instrumentation.targetContext
        val dir=File(context.cacheDir,"hit-editor-"+UUID.randomUUID());assertTrue(dir.mkdir())
        try{
            val frames=88200
            val times=listOf(5000,18300,33700,51000,75300)
            val original=File(dir,"original.wav")
            rhythmFixture(original,frames,times.map{it to 22000})
            val source=DrumRhythmAlignment.analyze(original,"snare")
            assertEquals(times.size,source.onsets.size)
            val partial=listOf(DrumMidi.Event(source.onsets[0]+300,38,105,true),DrumMidi.Event(source.onsets[2]+400,38,72,true))
            val locked=DrumHitTiming.prepare(source,partial,"snare").lock()
            assertEquals(0,locked.missing)
            assertEquals(times.size,locked.lockedCount)
            assertEquals(3,locked.hits.count{it.recovered})
            assertArrayEquals(source.onsets,locked.events().filter{it.on}.map{it.frame}.toLongArray())
            assertEquals(105,locked.hits.first().velocity)
            val changed=locked.move(locked.hits.first().id,locked.hits.first().frame+2205)
            assertEquals(locked.hits.first().frame+2205,changed.hits.first().frame)
            assertArrayEquals(source.onsets,changed.lock().events().filter{it.on}.map{it.frame}.toLongArray())

            // Dispatch actual touch gestures to the Android View. Drag one
            // shifted SFZ trigger onto the exact green original attack.
            instrumentation.runOnMainSync{
                var edited=changed
                val view=DrumHitTimelineView(context,changed,{id,frame,anchor->edited=edited.move(id,frame,anchor)}){_,_->}
                val density=context.resources.displayMetrics.density
                val w=(480*density).toInt()
                view.layout(0,0,w,(176*density).toInt())
                view.setWindow(0,44100)
                fun x(f:Long)=13*density+(w-26*density)*f/44100f
                fun event(action:Int,px:Float,y:Float){
                    val motion=android.view.MotionEvent.obtain(0L,10L,action,px,y*density,0)
                    try{assertTrue(view.onTouchEvent(motion))}finally{motion.recycle()}
                }
                val hit=changed.hits.first()
                event(android.view.MotionEvent.ACTION_DOWN,x(hit.frame),83f)
                event(android.view.MotionEvent.ACTION_MOVE,x(source.onsets.first()),83f)
                event(android.view.MotionEvent.ACTION_UP,x(source.onsets.first()),83f)
                assertEquals(source.onsets.first(),edited.hits.first().frame)
                assertEquals(locked.hits.first().velocity,edited.hits.first().velocity)
                view.setTimeline(edited,longArrayOf(source.onsets.first()+440))
                event(android.view.MotionEvent.ACTION_DOWN,x(source.onsets.first()+440),131f)
                event(android.view.MotionEvent.ACTION_MOVE,x(source.onsets.first()),131f)
                event(android.view.MotionEvent.ACTION_UP,x(source.onsets.first()),131f)
                assertEquals(source.onsets.first()-440,edited.hits.first().frame)
            }
            // The trigger times actually reach the native SFZ engine.
            rhythmFixture(File(dir,"sample.wav"),10000,listOf(1323 to 24000))
            val kit=File(dir,"snare.sfz")
            kit.writeText("<region> key=38 sample=sample.wav loop_mode=one_shot")
            val wav=File(dir,"corrected.wav")
            SfizzEngine.renderAligned(kit,locked.events(),frames.toLong(),wav,198.6)
            val audible=DrumRhythmAlignment.analyze(wav,"snare")
            assertTrue(AlignedWav.valid(wav,44100,frames.toLong()))
            assertTrue(DrumHitTiming.allAnchorsAudible(source.onsets,audible.onsets))
            val report=DrumRhythmAlignment.compare(source,audible,198.6)
            assertTrue(report.describe(),report.passed)
            val wrong=File(dir,"wrong.wav")
            SfizzEngine.renderAligned(kit,changed.events(),frames.toLong(),wrong,198.6)
            assertFalse(DrumHitTiming.allAnchorsAudible(source.onsets,DrumRhythmAlignment.analyze(wrong,"snare").onsets))
        }finally{dir.deleteRecursively()}
    }

    @Test fun recoveryVelocityRetryAndMeasuredWarning(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val dir=File(context.cacheDir,"hit-recovery-"+UUID.randomUUID());assertTrue(dir.mkdir())
        try{
            val frames=88200
            val locations=listOf(5000,18300,33700,51000,75300)
            val original=File(dir,"original.wav")
            rhythmFixture(original,frames,locations.map{it to 22000})
            val profile=DrumRhythmAlignment.analyze(original,"snare")
            assertEquals(5,profile.onsets.size)
            val input=profile.onsets.mapIndexed{i,a->DrumMidi.Event(a,38,if(i==2)40 else 90,true)}
            val plan=DrumHitTiming.prepare(profile,input,"snare").lock()
            val missed=longArrayOf(profile.onsets[2])
            val corrected=DrumHitTiming.correctVelocity(plan,missed)
            assertEquals(48,corrected.hits[2].velocity)
            assertTrue(plan.hits.map{it.frame}==corrected.hits.map{it.frame})
            assertEquals(plan.hits[0],corrected.hits[0])
            val weak=profile.copy(onsets=profile.onsets.filterIndexed{i,_->i!=2}.toLongArray(),strengths=FloatArray(0),weakOnsets=LongArray(0))
            val report=DrumRhythmAlignment.compare(profile,weak,198.6)
            assertFalse(report.passed);assertTrue(report.manualEligible)
            assertTrue(DrumHitTiming.mayManuallyConfirm(plan,report,true,true))
            assertFalse(DrumHitTiming.mayManuallyConfirm(plan,report,false,true))
            assertFalse(DrumHitTiming.mayManuallyConfirm(plan.remove(plan.hits[2].id),report,true,true))
            assertEquals(0,DrumHitTiming.verifyAudio(profile.onsets,weak).secondary)
            val evidence=weak.copy(weakOnsets=longArrayOf(profile.onsets[2]+90))
            assertEquals(1,DrumHitTiming.verifyAudio(profile.onsets,evidence).secondary)

            // Verify that bounded velocity changes actually reach native Sfizz
            // while absolute sample timestamps and full track length stay fixed.
            rhythmFixture(File(dir,"sample.wav"),10000,listOf(1323 to 24000))
            val kit=File(dir,"snare.sfz")
            kit.writeText("<region> key=38 sample=sample.wav loop_mode=one_shot amp_veltrack=100")
            val old=File(dir,"old.wav");val retry=File(dir,"retry.wav")
            SfizzEngine.renderAligned(kit,plan.events(),frames.toLong(),old,198.6)
            SfizzEngine.renderAligned(kit,corrected.events(),frames.toLong(),retry,198.6)
            fun peak(file:File,at:Long):Int{
                val b=ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
                var peak=0
                for(f in (at-441)..(at+441))for(ch in 0..1)
                    peak=maxOf(peak,kotlin.math.abs(b.getShort((44+f*4+ch*2).toInt()).toInt()))
                return peak
            }
            assertTrue(AlignedWav.valid(retry,44100,frames.toLong()))
            assertTrue(peak(retry,missed[0])>peak(old,missed[0]))
            assertEquals(peak(old,profile.onsets[0]),peak(retry,profile.onsets[0]))
            val measured=DrumRhythmAlignment.analyze(retry,"snare")
            val verified=DrumHitTiming.verifyAudio(profile.onsets,measured)
            assertTrue(DrumHitTiming.allAnchorsAudible(profile.onsets,verified.profile.onsets))
        }finally{dir.deleteRecursively()}
    }

    @Test fun liveAudioTrackIndependentFadersKeepClockAndExportParity(){
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val dir=File(ctx.cacheDir,"live-fader-fixture-"+UUID.randomUUID());check(dir.mkdir())
        val frames=44100L*3
        var player:com.musicstudiopro.replacement.LiveMixPlayer?=null
        try{
            fun stereo(name:String,l:Int,r:Int):File{
                val pcm=File(dir,name+".pcm")
                val b=ByteBuffer.allocate((frames*4).toInt()).order(ByteOrder.LITTLE_ENDIAN)
                repeat(frames.toInt()){b.putShort(l.toShort());b.putShort(r.toShort())}
                pcm.writeBytes(b.array())
                val wav=File(dir,name+".wav")
                com.musicstudiopro.replacement.PcmMixRenderer.render(listOf(com.musicstudiopro.replacement.PcmMixRenderer.Track(pcm)),wav,44100,frames,normalize=false)
                return wav
            }
            val a=stereo("guitar",12000,0);val b=stereo("snare",0,18000)
            val engine=com.musicstudiopro.replacement.ReplacementMixEngine(ctx)
            val fader=com.musicstudiopro.portable.VolumeFader
            val sources=mapOf("guitar" to a,"snare" to b)
            val live=engine.prepareLive(sources,emptyMap(),frames)
            val before=mapOf("guitar" to fader.UNITY,"snare" to fader.UNITY)
            val after=before+("snare" to fader.MAX_GAIN)
            val x=ShortArray(64);val y=ShortArray(64)
            live.plan.reader().use{r->r.read(0,32,before,x);r.read(32,32,after,y)}
            assertEquals(x[0],y[0]);assertTrue(y[1]>x[1])
            val wav=engine.renderWithFaderGains(sources,emptyMap(),frames,after)
            val bytes=ByteBuffer.wrap(wav.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            for(i in y.indices)assertEquals(y[i],bytes.getShort(44+32*4+2*i))
            val error=java.util.concurrent.atomic.AtomicReference<String?>(null)
            player=com.musicstudiopro.replacement.LiveMixPlayer(listOf(live),before){error.set(it)}
            fun waitFor(check:()->Boolean){
                val deadline=android.os.SystemClock.elapsedRealtime()+4000
                while(!check()&&error.get()==null&&android.os.SystemClock.elapsedRealtime()<deadline)Thread.sleep(20)
                assertNull(error.get());assertTrue(check())
            }
            waitFor{player!!.currentPosition>=100}
            val at=player!!.currentPosition
            player!!.setGains(after)
            waitFor{player!!.currentPosition>at+80}
            assertTrue(player!!.isPlaying)
            player!!.setGains(after+("guitar" to 0))
            val at2=player!!.currentPosition
            waitFor{player!!.currentPosition>at2+80}
            assertTrue(player!!.isPlaying)
            player!!.pause()
            waitFor{!player!!.isPlaying}
            player!!.close();player=null
            // Individual preview uses the same streaming player with just one
            // input. Its volume changes must not reset the transport either.
            val solo=engine.prepareLive(mapOf("guitar" to a),emptyMap(),frames)
            val unity=mapOf("guitar" to fader.UNITY)
            val low=mapOf("guitar" to fader.at(fader.UNITY_PROGRESS-12))
            val high=mapOf("guitar" to fader.MAX_GAIN)
            val soloUnity=ShortArray(8);val soloLow=ShortArray(8);val soloHigh=ShortArray(8)
            solo.plan.reader().use{reader->
                reader.read(0,4,unity,soloUnity)
                reader.read(4,4,low,soloLow)
                reader.read(8,4,high,soloHigh)
            }
            assertTrue(soloLow[0]>0&&soloLow[0]<soloUnity[0]&&soloHigh[0]>soloUnity[0])
            error.set(null)
            player=com.musicstudiopro.replacement.LiveMixPlayer(listOf(solo),unity){error.set(it)}
            waitFor{player!!.currentPosition>=100}
            val soloAt=player!!.currentPosition
            player!!.setGains(low)
            waitFor{player!!.currentPosition>soloAt+80}
            assertTrue(player!!.isPlaying)
            val soloAt2=player!!.currentPosition
            player!!.setGains(high)
            waitFor{player!!.currentPosition>soloAt2+80}
            assertTrue(player!!.isPlaying)
            player!!.close();player=null
        }finally{player?.close();dir.deleteRecursively()}
    }

}
