package com.musicstudiopro.replacement

import java.io.File
import java.security.MessageDigest

/** Renders already prepared PCM stems. Call on a worker thread.
 * Inputs must remain immutable during rendering.
 */
class FullTrackRenderer(private val cache: File) {
    @Synchronized fun render(tracks: List<PcmMixRenderer.Track>, rate: Int, frames: Long,
        cancelled: () -> Boolean = { false }, progress: (Double) -> Unit = {}): File {
        require(rate in 8000..96000 && frames in 1..1073741814L && tracks.isNotEmpty())
        check(cache.isDirectory || cache.mkdirs())
        val digest = MessageDigest.getInstance("SHA-256")
        fun add(s: String) { digest.update(s.toByteArray(Charsets.UTF_8)); digest.update(0.toByte()) }
        add("mix-v1:$rate:$frames")
        for (track in tracks) {
            require(track.pcm.isFile && track.pcm.length() == frames * 4)
            require(track.gain.isFinite() && track.gain in 0f..4f && track.pan.isFinite() && track.pan in -1f..1f)
            add("${track.gain}:${track.pan}")
            track.pcm.inputStream().buffered().use { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    if (cancelled()) throw java.util.concurrent.CancellationException()
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
        }
        val key = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        val output = File(cache, "$key.wav")
        if (cancelled()) throw java.util.concurrent.CancellationException()
        if (output.isFile && output.length() == 44 + frames * 4) {
            progress(1.0)
            return output
        }
        if (output.exists()) check(output.delete())
        PcmMixRenderer.render(tracks, output, rate, frames, cancelled, progress)
        return output
    }
}
