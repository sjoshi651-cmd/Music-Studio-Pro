package com.musicstudiopro

import android.content.Context
import android.net.Uri
import com.musicstudiopro.replacement.AlignedWav
import org.json.JSONObject
import java.io.File

/** Three-stage offline pipeline; preserves the independent audition outputs separately
 * from the six-stem mix so overlapping Mega heads cannot silently double-count audio. */
internal class RoformerOnlyPipeline(private val context:Context) {
    data class Output(val frames:Long,val base:Map<String,File>,val other:Map<String,File>,val drums:Map<String,File>) {
        val audition:Map<String,File> get() = base +
            other.mapKeys { "other__"+it.key } + drums.mapKeys { "drum__"+it.key }
        fun valid():Boolean = frames>0 && base.keys==MultiRoformerEngine.swNames.toSet() &&
            other.keys==AdvancedStemPipeline.allTargets && drums.keys==DrumSepEngine.names.toSet() &&
            audition.values.all { AlignedWav.valid(it,44100,frames) }
    }

    /** Pins are provided by the app only after Android parity approval, not by imported files. */
    fun separate(uri:Uri,dir:File,cancelled:()->Boolean={false},
        progress:(String,Long,Long)->Unit={_,_,_->}):Output {
        val pins=runCatching {
            JSONObject(context.assets.open("multi-roformer-approved.json").bufferedReader().use { it.readText() })
        }.getOrElse { error("BS-RoFormer SW and Mega 53 Android verification is pending. No legacy fallback.") }
        val engine=MultiRoformerEngine()
        val modelRoot=File(context.filesDir,"ai-models/multi-roformer")
        val sw=engine.readVerified(File(modelRoot,"sw"),"sw",pins.getString("sw_manifest_sha256"))
        val mega=engine.readVerified(File(modelRoot,"mega"),"mega",pins.getString("mega_manifest_sha256"))
        val drum=ModelManager(context).drumInstalled
        require(drum.isFile) { "Install verified DrumSep ONNX before separation." }
        ModelManager.verifyDigest(drum,DrumSepEngine.SHA)
        require(dir.mkdirs())
        try {
            val input=File(dir,"source.wav")
            val frames=engine.decode(context,uri,input,cancelled)
            require(dir.usableSpace >= (6L+53+4)*(44+frames*4)+32L*1024*1024) { "Insufficient storage for 63 output WAV files." }
            val base=engine.separate(sw,input,File(dir,"base"),cancelled){a,b->progress("1/3 BS-RoFormer SW",a,b)}
            require(base.keys==MultiRoformerEngine.swNames.toSet())
            input.delete()
            check(!cancelled())
            // Exact stage-one Other, never the original mixture or another base stem.
            val other=engine.separate(mega,base.getValue("other"),File(dir,"other"),cancelled){a,b->progress("2/3 Mega 53 — Other only",a,b)}
            check(!cancelled())
            // Exact stage-one Drums, not the Mega drum estimates.
            val drums=DrumSepEngine().separate(drum,base.getValue("drums"),File(dir,"drums"),cancelled){a,b->progress("3/3 DrumSep — Drums only",a,b)}
            val result=Output(frames,base,other,drums)
            require(result.valid() && !cancelled())
            return result
        } catch(t:Throwable) { dir.deleteRecursively();throw t }
    }
}
