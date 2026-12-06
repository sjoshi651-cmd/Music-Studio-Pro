package com.musicstudiopro.bollywood

import java.util.concurrent.CancellationException
import kotlin.math.roundToLong

/** Prepared stereo sound; reads bounded blocks without allocating a full-song layer. */
class BollywoodLoopEngine private constructor(
    private val pcm: FloatArray?,
    private val disk: java.io.RandomAccessFile?,
    val cycleFrames: Int,
    val startFrame: Long,
    val endFrame: Long,
    private val repeat: Boolean,
    private val rawPcm16: Boolean = false
) : java.io.Closeable {
    private val diskBytes = if (disk != null) ByteArray(4096*(if(rawPcm16) 4 else 8)) else null
    private val diskLength = disk?.length() ?: 0L
    private val diskBuffer = diskBytes?.let { java.nio.ByteBuffer.wrap(it).order(if (rawPcm16) java.nio.ByteOrder.LITTLE_ENDIAN else java.nio.ByteOrder.BIG_ENDIAN) }
    private val tail = if (disk != null) FloatArray(minOf(220,cycleFrames/8)*2) else null
    init {
        if (tail != null && tail.isNotEmpty()) readCycle(cycleFrames-tail.size/2,tail,0,tail.size/2)
    }
    private fun readCycle(offset: Int, dest: FloatArray, index: Int, frames: Int) {
        if (pcm != null) pcm.copyInto(dest,index,offset*2,(offset+frames)*2)
        else {
            val file = requireNotNull(disk)
            val bytes = requireNotNull(diskBytes)
            val buffer = requireNotNull(diskBuffer)
            if (rawPcm16) {
                val available = minOf(frames*4L,(diskLength-offset*4L).coerceAtLeast(0)).toInt()
                file.seek(offset*4L)
                file.readFully(bytes,0,available)
                buffer.clear()
                repeat(frames*2) { dest[index+it] = if (it < available/2) buffer.getShort().toFloat()/32768f else 0f }
            } else {
                file.seek(offset*8L); file.readFully(bytes,0,frames*8)
                buffer.clear()
                repeat(frames*2) { dest[index+it] = buffer.getFloat() }
            }
        }
    }
    override fun close() { disk?.close() }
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
            readCycle(offset,destination,dest,n)
            // Smooth the join without changing cycle length or musical timing.
            val fade = minOf(220, cycleFrames / 8)
            val needsFade = frame-startFrame < fade || audibleEndFrame-(frame+n) < fade ||
                (repeat && frame-startFrame >= cycleFrames && offset < fade)
            if (fade > 1 && needsFade) {
                for (i in 0 until n) {
                    val absolute = frame + i
                    val phase = offset + i
                    val gain = minOf(1f, (absolute-startFrame).toFloat()/fade,
                        (audibleEndFrame-1-absolute).toFloat()/fade).coerceAtLeast(0f)
                    for (ch in 0..1) {
                        val index = dest + i*2 + ch
                        if (repeat && absolute-startFrame >= cycleFrames && phase < fade) {
                            val weight = phase.toFloat()/fade
                            val tail = if (pcm != null) pcm[(cycleFrames-1-phase)*2+ch]
                                else requireNotNull(this.tail)[(fade-1-phase)*2+ch]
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
        fun prepareDisk(file: java.io.File, cycleFrames: Int, layer: BollywoodLayerSession.Layer,
                        songFrames: Long, rawPcm16: Boolean = false): BollywoodLoopEngine {
            require(cycleFrames in 1..44100*120 && file.isFile)
            require(if (rawPcm16) file.length() in 4L..cycleFrames*4L && file.length()%4L == 0L else file.length() == cycleFrames*8L)
            require(songFrames in 1..Long.MAX_VALUE/44100)
            require(layer.startMs >= 0 && layer.endMs > layer.startMs && layer.endMs <= Long.MAX_VALUE/44100)
            val start = (layer.startMs*44.1).roundToLong()
            val end = minOf(songFrames,(layer.endMs*44.1).roundToLong())
            require(start < end)
            val disk = java.io.RandomAccessFile(file,"r")
            try { return BollywoodLoopEngine(null,disk,cycleFrames,start,end,layer.repeat,rawPcm16) }
            catch (e: Throwable) { disk.close(); throw e }
        }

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
            return BollywoodLoopEngine(pcm, null, pcm.size/2, start, end, layer.repeat)
        }
    }
}
