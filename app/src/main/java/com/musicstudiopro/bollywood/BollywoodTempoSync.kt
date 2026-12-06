package com.musicstudiopro.bollywood

import kotlin.math.*
import java.util.concurrent.CancellationException

/** Offline stereo PCM tempo adjustment. Source BPM must be supplied or verified by caller. */
object BollywoodTempoSync {
    fun targetFrames(sourceFrames: Int, sourceBpm: Double, targetBpm: Double): Int {
        require(sourceFrames in 1..44100*120 && sourceBpm in 30.0..300.0 && targetBpm in 30.0..300.0)
        val frames = sourceFrames.toDouble() * sourceBpm / targetBpm
        require(frames <= 44100 * 120.0) { "Synchronized loop exceeds two-minute limit" }
        return frames.roundToInt().coerceAtLeast(1)
    }

    /** Interleaved stereo floats at 44.1 kHz; WSOLA uses the same offset for both channels. */
    fun stretch(input: FloatArray, sourceBpm: Double, targetBpm: Double,
                cancelled: () -> Boolean = { false }): FloatArray {
        require(input.size % 2 == 0 && input.isNotEmpty())
        val n = input.size / 2
        require(n <= 44100 * 120) { "Loop exceeds two-minute limit" }
        val length = targetFrames(n, sourceBpm, targetBpm)
        if (cancelled()) throw CancellationException()
        if (sourceBpm == targetBpm) return input.copyOf()
        val window = 1764
        val hop = window / 2
        val search = 441
        require(n >= window) { "Loop too short for pitch-preserving synchronization" }
        val output = FloatArray(length * 2)
        val first = minOf(window, length)
        input.copyInto(output, 0, 0, first * 2)
        var out = hop
        while (out < length) {
            if (cancelled()) throw CancellationException()
            val expected = (out.toDouble() * targetBpm / sourceBpm).roundToInt()
                .coerceIn(0, n - window)
            val overlap = minOf(hop, length - out)
            var best = expected
            var bestScore = Double.NEGATIVE_INFINITY
            val low = maxOf(0, expected - search)
            val high = minOf(n - window, expected + search)
            for (candidate in low..high step 8) {
                var dot = 0.0
                var aa = 0.0
                var bb = 0.0
                for (i in 0 until overlap step 8) {
                    for (ch in 0..1) {
                        val a = output[(out+i)*2+ch].toDouble()
                        val b = input[(candidate+i)*2+ch].toDouble()
                        dot += a*b; aa += a*a; bb += b*b
                    }
                }
                val score = dot / sqrt(maxOf(aa*bb, 1e-20)) -
                    0.001 * abs(candidate-expected) / search
                if (score > bestScore) { bestScore = score; best = candidate }
            }
            val count = minOf(window, length-out)
            for (i in 0 until count) {
                val weight = if (i < overlap) i.toFloat()/overlap else 1f
                for (ch in 0..1) {
                    val index = (out+i)*2+ch
                    output[index] = output[index]*(1f-weight) + input[(best+i)*2+ch]*weight
                }
            }
            out += hop
        }
        return output
    }

    /** Disk-backed WSOLA: source is little-endian stereo PCM16, destination is big-endian float PCM. */
    fun stretchFile(source: java.io.File, destination: java.io.File, sourceFrames: Int,
                    sourceBpm: Double, targetBpm: Double, cancelled: () -> Boolean = { false }): Int {
        require(sourceFrames in 1764..44100*120)
        require(sourceBpm != targetBpm)
        require(source.isFile && source.length() > 0 && source.length() % 4L == 0L && source.length() <= sourceFrames*4L)
        require(!destination.exists() && source.canonicalFile != destination.canonicalFile)
        val length = targetFrames(sourceFrames, sourceBpm, targetBpm)
        val window = 1764
        val hop = 882
        val search = 441
        val candidateBytes = ByteArray((window+search*2)*4)
        val candidates = FloatArray((window+search*2)*2)
        val pending = FloatArray(window*2)
        val outputBytes = ByteArray(hop*8)
        val inputBuffer = java.nio.ByteBuffer.wrap(candidateBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val outputBuffer = java.nio.ByteBuffer.wrap(outputBytes)
        fun checkCancel() { if (cancelled()) throw CancellationException() }
        val parent = requireNotNull(destination.absoluteFile.parentFile)
        require(parent.isDirectory && parent.usableSpace >= length*8L) { "Insufficient tempo output storage" }
        checkCancel()
        check(destination.createNewFile()) { "Tempo destination already exists" }
        var complete = false
        try {
            java.io.RandomAccessFile(source,"r").use { input ->
                val sourceBytes = input.length()
                destination.outputStream().buffered().use { output ->
                    var loadedStart = -1
                    var loadedFrames = -1
                    fun load(start: Int, frames: Int) {
                        if (start == loadedStart && frames == loadedFrames) return
                        candidates.fill(0f,0,frames*2)
                        val bytes = minOf(frames*4L,(sourceBytes-start*4L).coerceAtLeast(0)).toInt()
                        input.seek(start*4L)
                        input.readFully(candidateBytes,0,bytes)
                        inputBuffer.clear()
                        repeat(bytes/2) { candidates[it] = inputBuffer.getShort().toFloat()/32768f }
                        loadedStart = start; loadedFrames = frames
                    }
                    fun emit(frames: Int) {
                        outputBuffer.clear()
                        repeat(frames*2) { outputBuffer.putFloat(pending[it]) }
                        output.write(outputBytes,0,frames*8)
                        pending.copyInto(pending,0,frames*2,pending.size)
                        pending.fill(0f,pending.size-frames*2)
                    }
                    checkCancel()
                    load(0,window)
                    candidates.copyInto(pending,0,0,minOf(window,length)*2)
                    emit(minOf(hop,length))
                    var out = hop
                    while (out < length) {
                        checkCancel()
                        val expected = (out.toDouble()*targetBpm/sourceBpm).roundToInt().coerceIn(0,sourceFrames-window)
                        val low = maxOf(0,expected-search)
                        val high = minOf(sourceFrames-window,expected+search)
                        load(low,high-low+window)
                        val overlap = minOf(hop,length-out)
                        var best = expected
                        var bestScore = Double.NEGATIVE_INFINITY
                        var aa = 0.0
                        for (i in 0 until overlap step 8) {
                            for (ch in 0..1) {
                                val a = pending[i*2+ch].toDouble()
                                aa += a*a
                            }
                        }
                        for (candidate in low..high step 8) {
                            if ((candidate-low)%128 == 0) checkCancel()
                            var dot = 0.0; var bb = 0.0
                            for (i in 0 until overlap step 8) {
                                for (ch in 0..1) {
                                    val a = pending[i*2+ch].toDouble()
                                    val b = candidates[(candidate-low+i)*2+ch].toDouble()
                                    dot += a*b; bb += b*b
                                }
                            }
                            val score = dot/sqrt(maxOf(aa*bb,1e-20))-0.001*abs(candidate-expected)/search
                            if (score > bestScore) { bestScore = score; best = candidate }
                        }
                        for (i in 0 until minOf(window,length-out)) {
                            val weight = if (i < overlap) i.toFloat()/overlap else 1f
                            for (ch in 0..1) {
                                val index = i*2+ch
                                pending[index] = pending[index]*(1f-weight)+candidates[(best-low+i)*2+ch]*weight
                            }
                        }
                        emit(minOf(hop,length-out))
                        out += hop
                    }
                }
                check(input.length() == sourceBytes) { "Tempo source length changed" }
            }
            checkCancel()
            check(destination.length() == length*8L)
            complete = true
            return length
        } finally { if (!complete) destination.delete() }
    }
}
