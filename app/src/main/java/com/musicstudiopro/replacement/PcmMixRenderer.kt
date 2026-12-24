package com.musicstudiopro.replacement

import java.io.File
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import kotlin.math.roundToInt

/** Mixes aligned raw signed 16-bit little-endian stereo PCM tracks at a common sample rate.
 * Inputs must already be separated/rendered and resampled. Never modifies inputs.
 */
object PcmMixRenderer {
    data class Track(val pcm: File, val gain: Float = 1f, val pan: Float = 0f, val trim: Float = 1f)
    fun render(tracks: List<Track>, output: File, sampleRate: Int, frames: Long,
               cancelled: () -> Boolean = { false }, progress: (Double) -> Unit = {},
               normalize: Boolean = true, faderHeadroom: Boolean = false) {
        require(tracks.isNotEmpty() && sampleRate in 8000..96000 && frames in 1..1073741814L)
        require(tracks.all { it.pcm.isFile && it.pcm.length() == frames * 4 &&
            it.gain.isFinite() && it.gain in 0f..4f && it.trim.isFinite() && it.trim in 0.125f..32f && it.pan.isFinite() && it.pan in -1f..1f &&
            it.pcm.canonicalFile != output.canonicalFile })
        require(!faderHeadroom || normalize && tracks.all { it.gain <= 4f })
        require(!output.exists())
        val parent = requireNotNull(output.absoluteFile.parentFile)
        val temp = File.createTempFile("mix-", ".part", parent)
        val streams = mutableListOf<BufferedInputStream>()
        try {
            tracks.forEach { streams.add(BufferedInputStream(FileInputStream(it.pcm), 65536)) }
            // Legacy previews normalize the selected gains. The user mixer instead
            // measures the maximum possible peak across ALL fader positions from mute through +12 dB.
            // Its master scale depends only on the selected PCM and pan, never on
            // slider values, so raising a fader cannot turn down the entire mix.
            // Separate positive/negative sums also handle cancelling stems.
            var scale = 1.0
            if (normalize) {
                var peak = 0.0
                fun readSample(input: BufferedInputStream): Int {
                    val lo = input.read(); val hi = input.read()
                    check(lo >= 0 && hi >= 0) { "Unexpected PCM end" }
                    return (lo or (hi shl 8)).toShort().toInt()
                }
                var frame = 0L
                while (frame < frames) {
                    if (frame % 4096L == 0L) {
                        if (cancelled()) throw java.util.concurrent.CancellationException("Mix cancelled")
                        progress(0.5 * frame.toDouble() / frames)
                    }
                    if (faderHeadroom) {
                        var leftPositive=0.0; var leftNegative=0.0
                        var rightPositive=0.0; var rightNegative=0.0
                        for (i in tracks.indices) {
                            val t=tracks[i]
                            val l=readSample(streams[i])*t.trim*(1f-t.pan.coerceAtLeast(0f))
                            val r=readSample(streams[i])*t.trim*(1f+t.pan.coerceAtMost(0f))
                            if(l>=0f)leftPositive+=l else leftNegative-=l
                            if(r>=0f)rightPositive+=r else rightNegative-=r
                        }
                        // Each fader can independently reach about four times unity; muted
                        // tracks still count toward this bound to keep scale stable.
                        peak=maxOf(peak,4.0*maxOf(maxOf(leftPositive,leftNegative),
                            maxOf(rightPositive,rightNegative)))
                    } else {
                        var left = 0.0; var right = 0.0
                        for (i in tracks.indices) {
                            val t = tracks[i]
                            left += readSample(streams[i]) * t.trim * t.gain * (1f - t.pan.coerceAtLeast(0f))
                            right += readSample(streams[i]) * t.trim * t.gain * (1f + t.pan.coerceAtMost(0f))
                        }
                        peak = maxOf(peak, kotlin.math.abs(left), kotlin.math.abs(right))
                    }
                    frame++
                }
                if (peak > 29203.0) scale = 29203.0 / peak
                streams.forEach { it.close() }
                streams.clear()
                tracks.forEach { streams.add(BufferedInputStream(FileInputStream(it.pcm), 65536)) }
            }
            DataOutputStream(BufferedOutputStream(FileOutputStream(temp), 65536)).use { out ->
                fun le32(n: Long) { repeat(4) { out.writeByte((n shr (it * 8)).toInt()) } }
                fun le16(n: Int) { out.writeByte(n); out.writeByte(n shr 8) }
                out.writeBytes("RIFF"); le32(36 + frames * 4)
                out.writeBytes("WAVEfmt "); le32(16); le16(1); le16(2)
                le32(sampleRate.toLong()); le32(sampleRate.toLong() * 4); le16(4); le16(16)
                out.writeBytes("data"); le32(frames * 4)
                fun sample(input: BufferedInputStream): Int {
                    val lo = input.read(); val hi = input.read()
                    check(lo >= 0 && hi >= 0) { "Unexpected PCM end" }
                    return (lo or (hi shl 8)).toShort().toInt()
                }
                var frame = 0L
                while (frame < frames) {
                    if (frame % 4096L == 0L) {
                        if (cancelled()) throw java.util.concurrent.CancellationException("Mix cancelled")
                        progress(if (normalize) 0.5 + 0.5 * frame.toDouble() / frames else frame.toDouble() / frames)
                    }
                    var left = 0.0; var right = 0.0
                    for (i in tracks.indices) {
                        val t = tracks[i]
                        left += sample(streams[i]) * t.trim * t.gain * (1f - t.pan.coerceAtLeast(0f))
                        right += sample(streams[i]) * t.trim * t.gain * (1f + t.pan.coerceAtMost(0f))
                    }
                    le16((left * scale).roundToInt().coerceIn(-32768, 32767))
                    le16((right * scale).roundToInt().coerceIn(-32768, 32767))
                    frame++
                }
            }
            if (cancelled()) throw java.util.concurrent.CancellationException("Mix cancelled")
            check(temp.renameTo(output)) { "Cannot publish WAV" }
            progress(1.0)
        } finally {
            streams.forEach { runCatching { it.close() } }
            temp.delete()
        }
    }
}
