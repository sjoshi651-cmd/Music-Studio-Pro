package com.musicstudiopro.bollywood

import java.util.concurrent.CancellationException
import kotlin.math.roundToLong

/** Prepared stereo sound; reads bounded blocks without allocating a full-song layer. */
class BollywoodLoopEngine private constructor(
    private val pcm: FloatArray,
    val startFrame: Long,
    val endFrame: Long,
    private val repeat: Boolean
) {
    val cycleFrames: Int get() = pcm.size / 2
    val audibleEndFrame: Long get() = if (repeat) endFrame else minOf(endFrame, startFrame + cycleFrames)

    /** Overwrites destination with this layer only, including silence outside its active range. */
    fun read(firstFrame: Long, destination: FloatArray, cancelled: () -> Boolean = { false }) {
        require(firstFrame >= 0 && destination.size % 2 == 0)
        val count = destination.size / 2
        require(firstFrame <= Long.MAX_VALUE - count)
        destination.fill(0f)
        var frame = maxOf(firstFrame, startFrame)
        val stop = minOf(firstFrame + count, audibleEndFrame)
        while (frame < stop) {
            if (cancelled()) throw CancellationException()
            val offset = ((frame - startFrame) % cycleFrames).toInt()
            val n = minOf(stop - frame, (cycleFrames - offset).toLong(), 4096L).toInt()
            val dest = ((frame - firstFrame) * 2).toInt()
            pcm.copyInto(destination, dest, offset * 2, (offset + n) * 2)
            // Smooth the join without changing cycle length or musical timing.
            val fade = minOf(220, cycleFrames / 8)
            if (fade > 1) {
                for (i in 0 until n) {
                    val absolute = frame + i
                    val phase = offset + i
                    val gain = minOf(1f, (absolute-startFrame).toFloat()/fade,
                        (audibleEndFrame-1-absolute).toFloat()/fade).coerceAtLeast(0f)
                    for (ch in 0..1) {
                        val index = dest + i*2 + ch
                        if (repeat && absolute-startFrame >= cycleFrames && phase < fade) {
                            val weight = phase.toFloat()/fade
                            val tail = pcm[(cycleFrames-1-phase)*2+ch]
                            destination[index] = tail*(1f-weight) + destination[index]*weight
                        }
                        destination[index] *= gain
                    }
                }
            }
            frame += n
        }
    }

    companion object {
        fun prepare(input: FloatArray, layer: BollywoodLayerSession.Layer,
                    songFrames: Long, sourceBpm: Double? = null,
                    cancelled: () -> Boolean = { false },
                    takeOwnership: Boolean = false): BollywoodLoopEngine {
            require(songFrames in 1..Long.MAX_VALUE / 44100)
            require(input.isNotEmpty() && input.size % 2 == 0 && input.size <= 44100 * 120 * 2)
            require(layer.startMs >= 0 && layer.endMs > layer.startMs)
            require(layer.endMs <= Long.MAX_VALUE / 44100)
            val start = (layer.startMs * 44.1).roundToLong()
            val end = minOf(songFrames, (layer.endMs * 44.1).roundToLong())
            require(start < end)
            if (cancelled()) throw CancellationException()
            val pcm = if (layer.targetBpm != null && layer.targetBpm == sourceBpm) {
                if (takeOwnership) input else input.copyOf()
            } else if (layer.targetBpm != null) {
                BollywoodTempoSync.stretch(input, requireNotNull(sourceBpm) {
                    "Source BPM required for tempo synchronization"
                }, layer.targetBpm, cancelled)
            } else if (takeOwnership) input else input.copyOf()
            if (cancelled()) throw CancellationException()
            return BollywoodLoopEngine(pcm, start, end, layer.repeat)
        }
    }
}
