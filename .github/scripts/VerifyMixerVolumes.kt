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
    fun render(x:Int,y:Int)=renderer.render(listOf(PcmMixRenderer.Track(a,x/100f),PcmMixRenderer.Track(b,y/100f)),44100,frames)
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
    check(a.readBytes().contentEquals(before))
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
