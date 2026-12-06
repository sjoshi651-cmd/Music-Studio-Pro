package com.musicstudiopro

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.media.AudioFormat
import java.nio.ByteOrder

/** Streams decoded PCM without loading the entire song into memory. */
object AudioDecoder {
    data class Result(val sampleRate: Int, val channels: Int, val frames: Long)
    fun decode(context: Context, uri: Uri, cancelled: () -> Boolean = { false },
               consume: (FloatArray, Int, Int) -> Unit): Result {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("No audio track")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()
            var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var encoding = AudioFormat.ENCODING_PCM_16BIT
            var frames = 0L
            var inputEnded = false
            var outputEnded = false
            val info = MediaCodec.BufferInfo()
            var lastProgress = android.os.SystemClock.elapsedRealtime()
            while (!outputEnded) {
                if (cancelled()) throw java.util.concurrent.CancellationException()
                if (!inputEnded) {
                    val i = decoder.dequeueInputBuffer(10000)
                    if (i >= 0) {
                        val b = decoder.getInputBuffer(i)!!
                        b.clear()
                        val n = extractor.readSampleData(b, 0)
                        if (n < 0) {
                            decoder.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEnded = true
                        } else {
                            decoder.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                        lastProgress = android.os.SystemClock.elapsedRealtime()
                    }
                }
                val o = decoder.dequeueOutputBuffer(info, 10000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = decoder.outputFormat
                    rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    encoding = if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                } else if (o >= 0) {
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val b = decoder.getOutputBuffer(o)!!.duplicate().order(ByteOrder.nativeOrder())
                            b.position(info.offset)
                            b.limit(info.offset + info.size)
                            val bytes = when (encoding) {
                                AudioFormat.ENCODING_PCM_16BIT -> 2
                                AudioFormat.ENCODING_PCM_FLOAT -> 4
                                else -> error("Unsupported decoded PCM encoding: $encoding")
                            }
                            require(rate > 0 && channels in 1..32)
                            require(info.size % (bytes * channels) == 0)
                            val pcm = FloatArray(info.size / bytes) {
                                (if (bytes == 2) b.short / 32768f else b.float).also { require(it.isFinite()) { "Non-finite decoded PCM" } }
                            }
                            consume(pcm, rate, channels)
                            frames += pcm.size / channels
                        }
                        outputEnded = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    } finally { decoder.releaseOutputBuffer(o, false) }
                    lastProgress = android.os.SystemClock.elapsedRealtime()
                }
                check(android.os.SystemClock.elapsedRealtime() - lastProgress < 30000) { "Audio decoder stalled" }
            }
            check(frames > 0) { "Empty audio" }
            return Result(rate, channels, frames)
        } finally {
            try { codec?.let { runCatching { it.stop() }; it.release() } }
            finally { extractor.release() }
        }
    }
}
