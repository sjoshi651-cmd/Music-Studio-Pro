import com.musicstudiopro.portable.AndroidPortableImport
import com.musicstudiopro.portable.PortableProjectManifest
import com.musicstudiopro.replacement.AlignedWav
import java.io.File
import org.json.JSONObject
import org.json.JSONArray

fun testImport(snapshot:File,workspace:File){
    val project=File(workspace,"android-local");check(project.mkdir())
    val stems=File(workspace,"android-stems");check(stems.mkdir())
    val midi=File(workspace,"android-midi");check(midi.mkdir())
    val font=File(workspace,"fixture.sf2")
    val state=AndroidPortableImport.materialize(snapshot,project,stems,midi,
        {files->JSONArray().apply{for((name,f) in files)put(JSONObject().put("name",name).put("path",f.canonicalPath).put("bytes",f.length()).put("modified",f.lastModified()))}},
        {frames,base,other,drums,active->
            check(base.size==6 && active.size==6 && other.isEmpty() && drums.isEmpty())
            check((base.values+active.values).all{AlignedWav.valid(it,44100,frames)})
        },{it.length()==26L && it.readBytes().takeLast(4)==listOf<Byte>(0,-1,47,0)},
        {_,blob,_,_->check(blob!=null);blob!!.copyTo(font,overwrite=true);font},
        {it})
    val choices=state.getJSONArray("choices")
    check(choices.length()==1 && choices.getJSONObject(0).getString("id")=="piano")
    check(state.getJSONArray("midiGroup").getString(0)=="piano")
    check(state.getJSONArray("midi").length()==1)
    check(state.getJSONObject("output").getJSONArray("base").length()==6)
    check(File(project,"portable-import.json").isFile && AlignedWav.frames(File(project,"source.audio"))==441L)
    val manifest=PortableProjectManifest.decode(File(snapshot,"manifest.json").readBytes())
    manifest.verifyAssets(snapshot)
    println("ANDROID_PORTABLE_MATERIALIZATION PASS; canonical WAV and MIDI fixtures, local paths, recipe and group")
}
