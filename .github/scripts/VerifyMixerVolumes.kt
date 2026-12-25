import com.musicstudiopro.replacement.*
import com.musicstudiopro.portable.MixVolumeState
import com.musicstudiopro.portable.VolumeFader
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONObject
import kotlin.math.roundToInt

fun main(args:Array<String>){
    val root=File(args.single());check(root.isDirectory||root.mkdirs())
    val frames=16L
    fun raw(name:String,sample:Int):File{
        val b=ByteBuffer.allocate((frames*4).toInt()).order(ByteOrder.LITTLE_ENDIAN)
        repeat((frames*2).toInt()){b.putShort(sample.toShort())}
        return File(root,name).apply{writeBytes(b.array())}
    }
    val a=raw("a.pcm",1000);val b=raw("b.pcm",2000)
    val before=a.readBytes()
    val renderer=FullTrackRenderer(File(root,"mixes"))
    fun render(x:Int,y:Int)=renderer.renderFaders(listOf(PcmMixRenderer.Track(a,x/100f),PcmMixRenderer.Track(b,y/100f)),44100,frames)
    fun sample(f:File)=ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN).getShort(44).toInt()
    val preview=render(150,50)
    val stableScale=29203.0/(3000*16.0)
    check(sample(preview)==(2500*stableScale).roundToInt())
    check(preview==render(150,50))
    check(sample(render(100,100))==(3000*stableScale).roundToInt())
    check(sample(render(0,0))==0)
    check(sample(render(200,100))==(4000*stableScale).roundToInt())
    check(render(0,100)!=preview)
    val loud=raw("loud.pcm",26000)
    check(sample(renderer.render(listOf(PcmMixRenderer.Track(loud,2f)),44100,frames))==29203)
    // Regression: the old gain-dependent peak normalization makes 150%
    // and 200% identical on a loud track. The new fader path must not.
    val loudBefore=loud.readBytes()
    val old150=renderer.render(listOf(PcmMixRenderer.Track(loud,1.5f)),44100,frames)
    val old200=renderer.render(listOf(PcmMixRenderer.Track(loud,2f)),44100,frames)
    check(sample(old150)==sample(old200))
    fun solo(v:Int)=renderer.renderFaders(listOf(PcmMixRenderer.Track(loud,v/100f)),44100,frames)
    val v100=sample(solo(100));val v150=sample(solo(150));val v200=sample(solo(200))
    check(v100>0&&v100<v150&&v150<v200&&v200<29203)
    check(kotlin.math.abs(2*v150-3*v100)<=3)
    check(kotlin.math.abs(v200-2*v100)<=2)
    check(sample(solo(0))==0)
    check(solo(150)!=old150)
    check(solo(150)==solo(150))
    check(loud.readBytes().contentEquals(loudBefore))
    // Opposite polarity cancellation cannot hide possible overload when a
    // different fader is muted. All settings use one safe master scale.
    val opposite=raw("opposite.pcm",-18000)
    fun pair(x:Int,y:Int)=renderer.renderFaders(listOf(PcmMixRenderer.Track(loud,x/100f),PcmMixRenderer.Track(opposite,y/100f)),44100,frames)
    check(sample(pair(200,0))==v200)
    check(sample(pair(100,0))==v100)
    check(sample(pair(0,0))==0)
    val a100=sample(pair(100,100));val a150=sample(pair(150,100))
    check(kotlin.math.abs((a150-a100)*2-v100)<=4)
    for(x in listOf(0,50,100,150,200))for(y in listOf(0,50,100,150,200)){
        check(kotlin.math.abs(sample(pair(x,y)))<=29203)
    }
    println("MIX_FADER_BOOST_NO_RENORMALIZATION PASS 100=$v100 150=$v150 200=$v200")
    check(a.readBytes().contentEquals(before))
    // A quiet SFZ mic sample is not comparable to a louder original stem
    // until its uniform pre-fader level is calibrated.
    val quietPcm=raw("quiet-sfz.pcm",500);val originalPcm=raw("source-snare.pcm",8000)
    val quietWav=renderer.render(listOf(PcmMixRenderer.Track(quietPcm)),44100,frames)
    val sourceWav=renderer.render(listOf(PcmMixRenderer.Track(originalPcm)),44100,frames)
    val trim=ReplacementLevelMatch.trimWav(sourceWav,quietWav,frames)
    check(trim==16f)
    // Same baseline calibration for the raw PCM emitted by FluidSynth.
    check(ReplacementLevelMatch.trimPcm(sourceWav,quietPcm,frames)==trim)
    val silent=raw("silent-pcm.pcm",0)
    check(ReplacementLevelMatch.trimPcm(sourceWav,silent,frames)==1f)
    val guitar=raw("guitar.pcm",12000)
    fun mixed(g:Int,s:Int,match:Float=trim)=renderer.renderFaders(
        listOf(PcmMixRenderer.Track(guitar,g/100f),PcmMixRenderer.Track(quietPcm,s/100f,trim=match)),44100,frames)
    val guitar100=sample(mixed(100,0));val guitar33=sample(mixed(33,0))
    val snare100=sample(mixed(0,100));val snare200=sample(mixed(0,200))
    check(kotlin.math.abs(guitar33-0.33*guitar100)<=1.5)
    check(kotlin.math.abs(snare200-2*snare100)<=2)
    check(kotlin.math.abs(sample(mixed(33,200))-guitar33-snare200)<=2)
    check(sample(mixed(0,200))>sample(mixed(0,200,1f))*4)
    check(mixed(33,200)!=mixed(33,200,1f))
    check(sample(mixed(0,0))==0)
    check(quietWav==renderer.render(listOf(PcmMixRenderer.Track(quietPcm)),44100,frames))
    check(runCatching{ReplacementLevelMatch.trimWav(sourceWav,quietWav,frames){true}}.isFailure)
    println("SFZ_LEVEL_MATCH_AND_INDEPENDENT_FADERS PASS trim=$trim guitar33=$guitar33 snare100=$snare100 snare200=$snare200")
    val allowed=setOf("bass","piano","vocals")
    val values=mapOf("bass" to 0,"piano" to VolumeFader.fromStored(175.0),"vocals" to VolumeFader.UNITY)
    val report=MixVolumeState.withReport("BPM: 120",values,allowed)
    val restored=MixVolumeState.readReport(report,allowed)
    check(restored.inspection=="BPM: 120")
    check(restored.volumes==mapOf("bass" to 0,"piano" to 1_750_000))
    check(MixVolumeState.withReport(report,emptyMap(),allowed)=="BPM: 120")
    check(MixVolumeState.readReport("Old project",allowed).volumes.isEmpty())
    check(MixVolumeState.readReport(report.replace("175","2000"),allowed).volumes.isEmpty())
    check(runCatching{MixVolumeState.encode(mapOf("bass" to VolumeFader.MAX_GAIN+1))}.isFailure)
    check(runCatching{MixVolumeState.decode(JSONObject().put("unknown",20),allowed)}.isFailure)
    check(MixVolumeState.decode(JSONObject().put("bass",50.5),allowed)["bass"]==505_000)
    fun dbGain(db:Int)=VolumeFader.at(VolumeFader.UNITY_PROGRESS+db*VolumeFader.STEPS_PER_DB)
    fun dbSolo(db:Int)=renderer.renderFaders(listOf(PcmMixRenderer.Track(loud,VolumeFader.linear(dbGain(db)))),44100,frames)
    val minus6=sample(dbSolo(-6));val unity=sample(dbSolo(0));val plus6=sample(dbSolo(6));val plus12=sample(dbSolo(12))
    check(VolumeFader.at(0)==0&&VolumeFader.at(VolumeFader.UNITY_PROGRESS)==VolumeFader.UNITY)
    check(VolumeFader.label(0)=="Mute"&&VolumeFader.label(VolumeFader.UNITY)=="0.0 dB")
    check(VolumeFader.label(VolumeFader.MAX_GAIN)=="+24.0 dB")
    check(minus6<unity&&unity<plus6&&plus6<plus12&&plus12<=29203)
    check(kotlin.math.abs(minus6-unity*Math.pow(10.0,-6.0/20))<=2)
    check(kotlin.math.abs(plus12-unity*Math.pow(10.0,12.0/20))<=4)
    for(i in 0..VolumeFader.MAX_PROGRESS){
        val gain=VolumeFader.at(i)
        check(VolumeFader.progress(gain)==i)
        if(i>0)check(gain>VolumeFader.at(i-1))
        val state=mapOf("piano" to gain)
        val encoded=MixVolumeState.encode(state)
        val saved=MixVolumeState.decode(encoded,allowed)
        check((saved["piano"]?:VolumeFader.UNITY)==gain)
        val portable=MixVolumeState.readReport(MixVolumeState.withReport("BPM: 120",state,allowed),allowed)
        check((portable.volumes["piano"]?:VolumeFader.UNITY)==gain)
    }
    check(MixVolumeState.decode(JSONObject().put("piano",33),allowed)["piano"]==330000)
    check(MixVolumeState.decode(JSONObject().put("bass",200),allowed)["bass"]==2_000_000)
    check(runCatching{MixVolumeState.decode(JSONObject().put("bass",1600),allowed)}.isFailure)
    val plus24=sample(dbSolo(24))
    check(plus24>plus12&&plus24<=29203)
    check(kotlin.math.abs(plus24-unity*Math.pow(10.0,24.0/20))<=10)
    // Different channels isolate contributions exactly. Two consecutive blocks
    // use the same readers/clock; only the changed fader affects samples.
    val left=raw("left.pcm",18000);val right=raw("right.pcm",22000)
    val plan=FaderMixPlan.prepare(listOf(FaderMixPlan.Input("left",left,0,pan=-1f),
        FaderMixPlan.Input("right",right,0,pan=1f)),frames)
    val initial=mapOf("left" to VolumeFader.UNITY,"right" to VolumeFader.UNITY)
    val changed=initial+("left" to VolumeFader.MAX_GAIN)
    val one=ShortArray(8);val two=ShortArray(8);val three=ShortArray(8)
    plan.reader().use{r->
        r.read(0,4,initial,one);r.read(4,4,changed,two)
        r.read(8,4,changed+("left" to 0),three)
    }
    check(one[0]>0&&two[0]>one[0]&&three[0].toInt()==0)
    check(one[1]==two[1]&&two[1]==three[1])
    val streamedExport=File(root,"stream-parity.wav");plan.writeWav(streamedExport,44100,changed)
    val expected=ByteBuffer.wrap(streamedExport.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
    for(i in two.indices)check(two[i]==expected.getShort(44+4*4+i*2))
    val offline=renderer.renderFaders(listOf(PcmMixRenderer.Track(left,VolumeFader.linear(VolumeFader.MAX_GAIN),pan=-1f,gainUnits=VolumeFader.MAX_GAIN),
        PcmMixRenderer.Track(right,pan=1f,gainUnits=VolumeFader.UNITY)),44100,frames)
    check(offline.readBytes().contentEquals(streamedExport.readBytes()))
    println("LIVE_INDEPENDENT_BLOCK_GAIN_AND_EXPORT_PARITY PASS")
    // RAM-only cache: reuse unchanged entries, selectively rebuild modified
    // and added entries, remove deleted entries, force refresh and clear.
    val cache=PresetRamCache<String>();var scans=0
    val ca=File(root,"a.sf2").apply{writeText("preset-a")};val cb=File(root,"b.sf2").apply{writeText("preset-b")}
    fun read(files:List<File>,force:Boolean=false)=cache.read(files,"fixture",force){f->scans++;listOf(f.readText())}
    check(read(listOf(ca,cb))==listOf("preset-a","preset-b")&&scans==2)
    check(read(listOf(ca,cb)).size==2&&scans==2)
    ca.writeText("updated-preset-a");check(read(listOf(ca,cb))[0]=="updated-preset-a"&&scans==3)
    cb.delete();check(read(listOf(ca)).size==1&&scans==3)
    check(read(listOf(ca),true).size==1&&scans==4)
    cache.clear();check(read(listOf(ca)).size==1&&scans==5)
    println("TEMPORARY_PRESET_CACHE_INCREMENTAL_SCAN PASS")
    println("DECIBEL_FADER_GAIN_AND_RESTORE PASS minus6=$minus6 unity=$unity plus6=$plus6 plus12=$plus12")
    println("MIX_VOLUME_RENDER_AND_PORTABLE_STATE PASS")
}
