package com.musicstudiopro.bollywood

import kotlin.math.*
import java.util.concurrent.CancellationException

/** Offline stereo PCM tempo adjustment. Source BPM must be supplied or verified by caller. */
object BollywoodTempoSync {
    fun targetFrames(sourceFrames: Int, sourceBpm: Double, targetBpm: Double): Int {
        require(sourceFrames > 0 && sourceBpm in 30.0..300.0 && targetBpm in 30.0..300.0)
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
}
