package com.musicstudiopro

import android.content.Context
import android.net.Uri
import ai.onnxruntime.*
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.*

class InstrumentDetector(private val context: Context) {
    data class Hit(val model: String, val label: String, val score: Float)
    private data class Spec(val file: String, val labels: String, val rate: Int, val size: Int, val output: String, val classes: Int)
    private val specs = listOf(
        Spec("panns-cnn14-3s.onnx","panns-labels.txt",32000,96000,"probs",527),
        Spec("yamnet.onnx","yamnet-labels.txt",16000,15600,"probs",521)
    )
    private val instrumentWords = Regex("instrument|guitar|piano|keyboard|organ|synthesizer|violin|fiddle|cello|bass|drum|cymbal|percussion|flute|saxophone|trumpet|trombone|clarinet|oboe|harp|accordion|banjo|mandolin|ukulele|harmonica|xylophone|marimba|tabla|sitar|gong|tambourine|castanet|didgeridoo|bagpipe", RegexOption.IGNORE_CASE)
    @Synchronized fun detect(uri: Uri, cancelled: () -> Boolean = {false}, onModel: (String, FloatArray) -> Unit = {_,_->}): List<Hit> {
        val durationMs=runCatching {
            val reader=android.media.MediaMetadataRetriever()
            try { reader.setDataSource(context,uri);reader.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L }
            finally { reader.release() }
        }.getOrDefault(0L)
        val hits = mutableListOf<Hit>()
        for ((index,spec) in specs.withIndex()) {
            val phase="Identify "+(index+1)+"/"+specs.size+" — "+spec.file.substringBefore(".")
            ProcessingProgress.report(phase)
            var processed=0L
            val expected=durationMs*spec.rate/1000
            val labels=context.assets.open("models/"+spec.labels).bufferedReader().use { it.readLines() }
            require(labels.size==spec.classes)
            val model=BundledAssetCache.get(context,"models/"+spec.file,File(context.cacheDir,spec.file),cancelled)
            val env=OrtEnvironment.getEnvironment()
            val maxima=FloatArray(spec.classes)
            OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(2)
                env.createSession(model.absolutePath,options).use { session ->
                    val input=session.inputNames.single()
                    val window=FloatArray(spec.size)
                    var used=0
                    var sourceRate=0
                    var resampler: BasicPitchEngine.Resampler? = null
                    fun infer() {
                        check(!cancelled()) { "Cancelled" }
                        OnnxTensor.createTensor(env,FloatBuffer.wrap(window),longArrayOf(1,spec.size.toLong())).use { tensor ->
                            session.run(mapOf(input to tensor)).use { result ->
                                val rows=result.get(spec.output).get().value as Array<*>
                                for (row in rows) {
                                    val scores=row as FloatArray
                                    require(scores.size==spec.classes)
                                    for (i in scores.indices) {
                                        require(scores[i].isFinite() && scores[i] in 0f..1f)
                                        maxima[i]=max(maxima[i],scores[i])
                                    }
                                }
                            }
                        }
                        processed+=used
                        ProcessingProgress.report(phase,processed,expected)
                        used=0
                    }
                    AudioDecoder.decode(context,uri,cancelled) { pcm,rate,channels ->
                        if (sourceRate==0) {
                            sourceRate=rate
                            resampler=BasicPitchEngine.Resampler(rate,spec.rate) { sample ->
                                window[used++]=sample
                                if(used==window.size) infer()
                            }
                        }
                        require(rate==sourceRate)
                        for (i in pcm.indices step channels) {
                            var mono=0.0
                            for(c in 0 until channels) mono+=pcm[i+c]
                            resampler!!.accept((mono/channels).toFloat())
                        }
                    }
                    resampler?.finish()
                    if(used>0) { window.fill(0f,used); infer() }
                }
            }
            onModel(spec.file,maxima.copyOf())
            hits+=labels.indices.filter { instrumentWords.containsMatchIn(labels[it]) && maxima[it]>=0.15f }
                .sortedByDescending { maxima[it] }.take(15).map { Hit(spec.file,labels[it],maxima[it]) }
        }
        return hits
    }
}
