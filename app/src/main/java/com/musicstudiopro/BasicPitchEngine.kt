package com.musicstudiopro

import android.content.Context
import android.net.Uri
import ai.onnxruntime.*
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.nio.FloatBuffer
import kotlin.math.*

/** Streaming transcription. Model frame probabilities are estimates, not ground truth. */
class BasicPitchEngine(private val context: Context) {
    data class Note(val start: Double, val end: Double, val pitch: Int, val velocity: Int, val bends: List<Int>)
    companion object {
        const val RATE = 22050
        const val WINDOW = 43844
        const val HOP = 256
        const val ROWS = 172
        const val OVERLAP = 30
        const val STRIDE = (ROWS - OVERLAP) * HOP
    }
    fun transcribe(uri: Uri, cancelled: () -> Boolean = { false },
                   checkpoint: File? = null, progress: (Long) -> Unit = {}): List<Note> {
        val env = OrtEnvironment.getEnvironment()
        val model = File(context.cacheDir, "basic-pitch-nmp.onnx")
        if (!model.isFile) {
            val tmp = File.createTempFile("pitch-", ".part", context.cacheDir)
            try {
                context.assets.open("models/nmp.onnx").use { input -> tmp.outputStream().use { input.copyTo(it) } }
                check(tmp.renameTo(model))
            } finally { tmp.delete() }
        }
        // Journal stores complete inference windows, not partial decoder state.
        // Replaying probabilities reconstructs notes spanning a checkpoint exactly.
        val identity = if (checkpoint != null) {
            val source = File(requireNotNull(uri.path))
            require(uri.scheme == "file" && source.isFile)
            val digest = MessageDigest.getInstance("SHA-256")
            for (file in listOf(source,model)) file.inputStream().buffered().use { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    if (cancelled()) throw java.util.concurrent.CancellationException()
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer,0,n)
                }
            }
            digest.digest()
        } else null
        val journal = checkpoint?.let { RandomAccessFile(it,"rw") }
        try {
        val header = 36L
        val payloadSize = (ROWS-OVERLAP)*440*4
        val record = payloadSize.toLong()+4
        if (journal != null) {
            if (journal.length() >= header) {
                journal.seek(0)
                val magic = journal.readInt()
                val hash = ByteArray(32)
                journal.readFully(hash)
                if (magic != 0x42503103 || !hash.contentEquals(identity!!)) journal.setLength(0)
            } else journal.setLength(0)
            if (journal.length()==0L) {
                journal.writeInt(0x42503103); journal.write(identity!!)
            }
            journal.setLength(header+(journal.length()-header)/record*record)
        }
        var windowIndex = 0L
        val decoder = NoteDecoder()
        val window = FloatArray(WINDOW)
        var used = OVERLAP * HOP / 2
        var samples = 0L
        var frame = 0L
        var resampler: Resampler? = null
        var sourceRate = 0
        OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(2)
            env.createSession(model.absolutePath, options).use { session ->
                val input = session.inputNames.single()
                fun infer(final: Boolean) {
                    if (cancelled()) throw java.util.concurrent.CancellationException()
                    val offset = header + windowIndex * record
                    if (!final && journal != null && journal.length() >= offset + record) {
                        journal.seek(offset)
                        val bytes = ByteArray(payloadSize)
                        journal.readFully(bytes)
                        val expected = journal.readInt()
                        val crc = java.util.zip.CRC32().apply { update(bytes) }.value.toInt()
                        if (crc == expected) {
                            val data = java.nio.ByteBuffer.wrap(bytes)
                            repeat(ROWS-OVERLAP) {
                                val notes = FloatArray(88) { data.float }
                                val onsets = FloatArray(88) { data.float }
                                val contour = FloatArray(264) { data.float }
                                decoder.accept(frame++,notes,onsets,contour)
                            }
                            windowIndex++
                            progress(samples)
                            return
                        }
                        journal.setLength(offset)
                    }
                    val payload = if (!final && journal != null) {
                        check(checkpoint!!.parentFile!!.usableSpace >= record + 16L*1024*1024) {
                            "Not enough storage for MIDI checkpoint. Free space and resume."
                        }
                        journal.seek(offset)
                        java.nio.ByteBuffer.allocate(payloadSize)
                    } else null
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(window), longArrayOf(1,WINDOW.toLong(),1)).use { tensor ->
                        session.run(mapOf(input to tensor)).use { result ->
                            fun rows(name: String, width: Int): Array<FloatArray> {
                                val value = result.get(name).get().value as Array<*>
                                val batch = value.single() as Array<*>
                                require(batch.size == ROWS)
                                return Array(ROWS) { i -> (batch[i] as FloatArray).also { require(it.size == width && it.all { v -> v.isFinite() }) } }
                            }
                            val contour = rows("StatefulPartitionedCall:0",264)
                            val notes = rows("StatefulPartitionedCall:1",88)
                            val onsets = rows("StatefulPartitionedCall:2",88)
                            for (i in OVERLAP/2 until ROWS-OVERLAP/2) {
                                if (final && frame * HOP >= samples) break
                                decoder.accept(frame++, notes[i], onsets[i], contour[i])
                                if (payload != null) {
                                    for (v in notes[i]) payload.putFloat(v)
                                    for (v in onsets[i]) payload.putFloat(v)
                                    for (v in contour[i]) payload.putFloat(v)
                                }
                            }
                        }
                    }
                    if (payload != null && journal != null) {
                        check(payload.position()==payloadSize)
                        val bytes = payload.array()
                        journal.write(bytes)
                        journal.writeInt(java.util.zip.CRC32().apply { update(bytes) }.value.toInt())
                        journal.fd.sync()
                    }
                    if (!final) windowIndex++
                    progress(samples)
                }
                fun append(v: Float) {
                    window[used++] = v
                    samples++
                    if (used == WINDOW) {
                        infer(false)
                        window.copyInto(window,0,STRIDE,WINDOW)
                        used = WINDOW - STRIDE
                    }
                }
                AudioDecoder.decode(context,uri,cancelled) { pcm, rate, channels ->
                    require(rate > 0 && channels > 0)
                    if (sourceRate == 0) {
                        sourceRate = rate
                        resampler = Resampler(rate, emit = ::append)
                    }
                    require(sourceRate == rate)
                    for (i in pcm.indices step channels) {
                        var mono = 0.0
                        for (c in 0 until channels) mono += pcm[i+c]
                        resampler!!.accept((mono/channels).toFloat())
                    }
                }
                resampler?.finish()
                while (frame * HOP < samples) {
                    window.fill(0f,used)
                    infer(true)
                    window.copyInto(window,0,STRIDE,WINDOW)
                    used = WINDOW - STRIDE
                }
            }
        }
        return decoder.finish(samples.toDouble()/RATE)
        } finally { journal?.close() }
    }

    /** Rational-clock windowed sinc resampler with bounded history and zero-phase alignment. */
    class Resampler(private val rate: Int, private val targetRate: Int = RATE, private val emit: (Float)->Unit) {
        private val radius = 32
        private val ring = FloatArray(128)
        private var count = 0L
        private var output = 0L
        private val cutoff = min(1.0,targetRate.toDouble()/rate)*0.94
        init { require(rate in 1000..384000 && targetRate in 1000..384000) }
        fun accept(value: Float) {
            require(value.isFinite())
            if (rate == targetRate) { emit(value); return }
            ring[(count%ring.size).toInt()] = value
            count++
            drain(false)
        }
        private fun drain(final: Boolean) {
            while (true) {
                val numerator = output*rate
                val center = numerator/targetRate
                if (final) {
                    if (numerator >= count*targetRate) break
                } else if (center+radius >= count) break
                val fraction = (numerator%targetRate).toDouble()/targetRate
                var sum = 0.0
                var norm = 0.0
                for (k in -radius+1..radius) {
                    val distance = k-fraction
                    val x = PI*cutoff*distance
                    val sinc = if(abs(x)<1e-12) cutoff else cutoff*sin(x)/x
                    val weight = sinc*(0.5+0.5*cos(PI*distance/radius))
                    val index = center+k
                    if(index in 0 until count) {
                        check(count-index<=ring.size)
                        sum += ring[(index%ring.size).toInt()]*weight
                    }
                    norm += weight
                }
                emit((sum/norm).toFloat().coerceIn(-1f,1f))
                output++
            }
        }
        fun finish() = drain(true)
    }

    /** Independent per-pitch state permits overlapping notes and repeated onsets. */
    class NoteDecoder {
        private data class Active(val start: Long, var peak: Float, val bends: MutableList<Int>, var quiet: Int = 0)
        private val active = arrayOfNulls<Active>(88)
        private val notes = mutableListOf<Note>()
        private var lastFrame = 0L
        private fun close(p: Int, end: Long) {
            val a = active[p] ?: return
            active[p] = null
            if (end-a.start < 5) return
            notes.add(Note(a.start*HOP.toDouble()/RATE,end*HOP.toDouble()/RATE,p+21,
                (a.peak*127).roundToInt().coerceIn(1,127),a.bends.take((end-a.start).toInt())))
        }
        fun accept(frame: Long, note: FloatArray, onset: FloatArray, contour: FloatArray) {
            require(note.size==88 && onset.size==88 && contour.size==264)
            lastFrame = frame
            for (p in 0 until 88) {
                var a = active[p]
                if (a != null && onset[p]>=0.5f && frame-a.start>=5 && a.quiet>0) {
                    close(p,frame-a.quiet); a=null
                }
                if (a==null && (onset[p]>=0.5f || note[p]>=0.5f)) {
                    a=Active(frame,note[p],mutableListOf()); active[p]=a
                }
                if (a!=null) {
                    a.peak=max(a.peak,note[p])
                    a.quiet=if(note[p]<0.3f) a.quiet+1 else 0
                    val center=p*3
                    val best=(max(0,center-3)..min(263,center+3)).maxByOrNull { contour[it] } ?: center
                    a.bends.add(if(contour[best]>=0.3f) (best-center)*100/3 else 0)
                    if(a.quiet>=4) close(p,frame-a.quiet+1)
                }
            }
        }
        fun finish(duration: Double): List<Note> {
            for(p in 0 until 88) close(p,lastFrame+1)
            return notes.mapNotNull { n -> if(n.start>=duration) null else n.copy(end=min(n.end,duration)) }
                .sortedWith(compareBy<Note>{it.start}.thenBy{it.pitch})
        }
    }
}
