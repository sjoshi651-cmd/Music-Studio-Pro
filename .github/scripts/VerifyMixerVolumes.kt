import com.musicstudiopro.replacement.*
import com.musicstudiopro.portable.MixVolumeState
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONObject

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
    check(sample(preview)==2500)
    check(preview==render(150,50))
    check(sample(render(100,100))==3000)
    check(sample(render(0,0))==0)
    check(sample(render(200,100))==4000)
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
    check(v100>0&&v100<v150&&v150<v200&&v200==29203)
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
    check(sample(pair(200,0))==29203)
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
    val values=mapOf("bass" to 0,"piano" to 175,"vocals" to 100)
    val report=MixVolumeState.withReport("BPM: 120",values,allowed)
    val restored=MixVolumeState.readReport(report,allowed)
    check(restored.inspection=="BPM: 120")
    check(restored.volumes==mapOf("bass" to 0,"piano" to 175))
    check(MixVolumeState.withReport(report,emptyMap(),allowed)=="BPM: 120")
    check(MixVolumeState.readReport("Old project",allowed).volumes.isEmpty())
    check(MixVolumeState.readReport(report.replace("175","275"),allowed).volumes.isEmpty())
    check(runCatching{MixVolumeState.encode(mapOf("bass" to 201))}.isFailure)
    check(runCatching{MixVolumeState.decode(JSONObject().put("unknown",20),allowed)}.isFailure)
    check(runCatching{MixVolumeState.decode(JSONObject().put("bass",50.5),allowed)}.isFailure)
    println("MIX_VOLUME_RENDER_AND_PORTABLE_STATE PASS")
}
