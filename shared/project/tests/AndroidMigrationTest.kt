import com.musicstudiopro.portable.AndroidLegacyMigration
import java.io.File
import org.json.JSONObject
import org.json.JSONArray

fun testMigration(root:File){
    val f=File(root,"legacy-audio");f.writeText("original audio")
    val snapshot=File(root,"legacy-snapshot");check(snapshot.mkdir())
    val state=JSONObject().put("name","Legacy song").put("modified",1700000000000L).put("bpm",120).put("key","C major")
        .put("hits",JSONArray()).put("choices",JSONArray()).put("midi",JSONArray()).put("models",JSONArray())
        .put("instruments",JSONArray()).put("playbackSelection",JSONArray()).put("midiSelection",JSONArray()).put("included",JSONArray())
    val result=AndroidLegacyMigration.snapshot("11111111-1111-4111-8111-111111111111",f.canonicalFile,state,snapshot.canonicalFile,{_,_->emptyMap()},{error("unexpected font")},{error("unexpected model")})
    check(f.readText()=="original audio");check(result.assets.size==1)
    result.verifyAssets(snapshot)
    println("ANDROID_LEGACY_SNAPSHOT PASS")
}
