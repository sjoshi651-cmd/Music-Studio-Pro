package com.musicstudiopro

import android.net.Uri
import android.content.Intent
import android.os.PowerManager
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.runner.RunWith
import java.io.*
import kotlin.math.sin

@RunWith(AndroidJUnit4::class)
class AdvancedPipelineRuntimeTest {
    @Test fun rejectOverlappingTargets(){
        check(runCatching{AdvancedStemPipeline.validateTargets(listOf("wind","flute"))}.isFailure)
        check(runCatching{AdvancedStemPipeline.validateTargets(listOf("guitar","electric-guitar"))}.isFailure)
        check(runCatching{AdvancedStemPipeline.validateTargets(listOf("kick"),true)}.isFailure)
        check(runCatching{AdvancedStemPipeline.validateTargets(listOf("acoustic-guitar","electric-guitar","lead-vocal"))}.isSuccess)
        AdvancedStemPipeline.validateTargets(listOf("flute","violin"))
    }
    @Test fun combinedInference(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val root=kotlin.io.path.createTempDirectory(context.cacheDir.toPath(),"combined-").toFile()
        try{
            val sw=SwParityRuntimeTest.candidate(context)
            val frames=220500 // five seconds exercises more than one mobile SW window
            val input=File(root,"input.wav")
            DataOutputStream(input.outputStream().buffered()).use{out->
                fun i(v:Int)=out.writeInt(Integer.reverseBytes(v))
                fun s(v:Int)=out.writeShort(java.lang.Short.reverseBytes(v.toShort()).toInt())
                out.writeBytes("RIFF");i(36+frames*4);out.writeBytes("WAVEfmt ")
                i(16);s(1);s(2);i(44100);i(176400);s(4);s(16);out.writeBytes("data");i(frames*4)
                repeat(frames){n->s((1000*sin(2*Math.PI*440*n/44100)).toInt());s((1000*sin(2*Math.PI*731*n/44100)).toInt())}
            }
            val stages=mutableSetOf<String>()
            val swProgress=mutableListOf<Long>()
            val pipeline=RoformerOnlyPipeline(context)
            val progress:(String,Long,Long)->Unit={stage,done,_->
                if(stage.startsWith("1/3 ")) swProgress.add(done)
                if(stage.matches(Regex("[123]/3 .*"))) stages.add(stage.substringBefore(" "))
            }
            val initial=screenOffSw(pipeline,Uri.fromFile(input),File(root,"sw-only"),sw,progress)
            check(initial.valid() && initial.active==initial.base && initial.other.isEmpty() && initial.drums.isEmpty())
            check(stages==setOf("1/3"))
            check(swProgress.count { it>0 }>=2 && swProgress.last()==frames.toLong())
            val hashes=initial.base.mapValues { (_,file)->java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toList() }
            stages.clear()
            // Drums can run first, without installing any Other specialist for this session.
            val drumOnly=pipeline.refineDrums(initial,File(root,"drums-only"),progress=progress)
            check(drumOnly.valid() && drumOnly.other.isEmpty() && drumOnly.active["other"]==initial.base["other"])
            check(stages==setOf("3/3") && drumOnly.base==initial.base)
            stages.clear()
            for(name in listOf("wind-production.onnx","model-manifest.json")){
                context.assets.open("roformer-test/"+name).use{input->File(root,name).outputStream().use{input.copyTo(it)}}
            }
            val model=RoformerEngine.Model.read(File(root,"wind-production.onnx"),File(root,"model-manifest.json"))
            val installed=RoformerModelStore(context).install(Uri.fromFile(model.file),Uri.fromFile(File(root,"model-manifest.json")),model.sha)
            val catalog=DriveRoformerDownloads.parseCatalog(context.assets.open("private-model-catalog.json").bufferedReader().use { it.readText() })
            val candidate=if(model.spec.samples==176400 && catalog.none { it.target=="wind" && it.sha==model.sha }) mapOf("wind" to installed) else null
            val result=pipeline.otherUsing(drumOnly,File(root,"other-only"),setOf("wind"),progress=progress,candidateSpecialists=candidate)
            check(stages==setOf("2/3") && result.base==initial.base && result.drums==drumOnly.drums)
            check(initial.base.mapValues { (_,file)->java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toList() }==hashes)
            stages.clear()
            check(pipeline.refineDrums(result,File(root,"unused-drum"),progress=progress)==result)
            check(pipeline.otherUsing(result,File(root,"unused-other"),setOf("wind"),progress=progress,candidateSpecialists=candidate)==result)
            check(stages.isEmpty())
            val base=result.base
            check(result.valid() && result.other.keys==setOf("wind") && result.drums.keys==Mdx23cDrumEngine.names.toSet())
            check(result.active.keys==setOf("bass","vocals","guitar","piano","kick","snare","toms","hh","ride","crash","drums_residual","wind","other_residual"))
            check(result.active.values.all{it.length()==44L+frames*4})
            for(name in listOf("bass","vocals","guitar","piano"))check(result.active[name]==base[name])
            for((parent,children) in mapOf("drums" to listOf("kick","snare","toms","hh","ride","crash","drums_residual"),"other" to listOf("wind","other_residual"))){
                val original=DataInputStream(base.getValue(parent).inputStream().buffered())
                val streams=children.map{DataInputStream(result.active.getValue(it).inputStream().buffered())}
                try{
                    original.skipBytes(44);streams.forEach{it.skipBytes(44)}
                    repeat(frames*2){
                        val expected=java.lang.Short.reverseBytes(original.readShort()).toInt()
                        check(streams.sumOf{java.lang.Short.reverseBytes(it.readShort()).toInt()}==expected)
                    }
                }finally{original.close();streams.forEach{it.close()}}
            }
        }finally{root.deleteRecursively()}
    }

    /** Real two-window SW inference on a stopped Activity, protected by the production foreground service. */
    private fun screenOffSw(pipeline:RoformerOnlyPipeline,uri:Uri,dir:File,sw:MultiRoformerEngine.Model,
        progress:(String,Long,Long)->Unit):RoformerOnlyPipeline.Output {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val context=instrumentation.targetContext
        val power=context.getSystemService(PowerManager::class.java)
        fun shell(command:String) {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes() }
        }
        fun waitFor(description:String,predicate:()->Boolean) {
            val end=android.os.SystemClock.elapsedRealtime()+30000
            while(!predicate() && android.os.SystemClock.elapsedRealtime()<end) Thread.sleep(100)
            check(predicate()) { description }
        }
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        val activity=instrumentation.startActivitySync(Intent(context,ProcessingProbeActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ProcessingProbeActivity
        val go=CountDownLatch(1)
        val finished=CountDownLatch(1)
        val progressedWhileLocked=AtomicBoolean(false)
        val result=AtomicReference<Result<RoformerOnlyPipeline.Output>>()
        var job:kotlinx.coroutines.Job?=null
        try {
            instrumentation.runOnMainSync {
                job=ProcessingProgress.launch(activity,activity.lifecycleScope,"BS-RoFormer SW",{}) {
                    val running=kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                    try {
                        result.set(runCatching {
                            withContext(Dispatchers.IO) {
                                check(go.await(60,TimeUnit.SECONDS))
                                pipeline.baseUsing(uri,dir,sw,cancelled={running?.isActive==false},progress={name,done,total ->
                                    ProcessingProgress.report(name,done,total)
                                    if(done>0 && !power.isInteractive && activity.stopped) progressedWhileLocked.set(true)
                                    progress(name,done,total)
                                })
                            }
                        })
                    } finally { finished.countDown() }
                }
            }
            waitFor("Foreground service failed to acquire processing protection") {
                val id=ProcessingProgress.current?.id
                id!=null && ProcessingForegroundService.protectedTaskId==id
            }
            shell("input keyevent KEYCODE_SLEEP")
            waitFor("Screen did not turn off or Activity did not stop") { !power.isInteractive && activity.stopped }
            go.countDown()
            check(finished.await(8,TimeUnit.MINUTES)) { "Screen-off SW timed out" }
            check(!power.isInteractive && progressedWhileLocked.get()) { "No real SW inference progress while screen off" }
            val output=requireNotNull(result.get()).getOrThrow()
            check(output.valid())
            android.util.Log.i("ProcessingProbe","SCREEN_OFF_SW PASS: six aligned stems completed while display off")
            return output
        } finally {
            go.countDown()
            job?.cancel()
            shell("input keyevent KEYCODE_WAKEUP")
            shell("wm dismiss-keyguard")
            instrumentation.runOnMainSync { activity.finish() }
            waitFor("Foreground service protection not released") { ProcessingForegroundService.protectedTaskId==0L }
        }
    }

}
