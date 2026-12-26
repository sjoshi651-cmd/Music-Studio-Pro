package com.musicstudiopro.replacement

import java.io.File
import java.security.MessageDigest

/** Renders already prepared PCM stems. Call on a worker thread.
 * Inputs must remain immutable during rendering.
 */
class FullTrackRenderer(private val cache: File) {
    @Synchronized fun render(tracks: List<PcmMixRenderer.Track>, rate: Int, frames: Long,
        cancelled: () -> Boolean = { false }, progress: (Double) -> Unit = {}): File =
        renderInternal(tracks,rate,frames,false,cancelled,progress)

    /** Stable master headroom for adjustable dB faders.
     * Separate cache namespace invalidates old gain-normalized mixer previews. */
    @Synchronized fun renderFaders(tracks:List<PcmMixRenderer.Track>,rate:Int,frames:Long,
        cancelled:()->Boolean={false},progress:(Double)->Unit={}):File =
        renderInternal(tracks,rate,frames,true,cancelled,progress)

    private fun renderInternal(tracks:List<PcmMixRenderer.Track>,rate:Int,frames:Long,
        faderHeadroom:Boolean,cancelled:()->Boolean,progress:(Double)->Unit):File {
        require(rate in 8000..96000 && frames in 1..1073741814L && tracks.isNotEmpty())
        check(cache.isDirectory || cache.mkdirs())
        val digest = MessageDigest.getInstance("SHA-256")
        fun add(s: String) { digest.update(s.toByteArray(Charsets.UTF_8)); digest.update(0.toByte()) }
        add(if(faderHeadroom)"mix-fader-v5:$rate:$frames" else "mix-v1:$rate:$frames")
        for (track in tracks) {
            require(track.pcm.isFile && track.pcm.length() == frames * 4)
            require(track.gain.isFinite() && track.gain in 0f..(if(faderHeadroom)16f else 4f) && track.pan.isFinite() && track.pan in -1f..1f)
            require(track.trim.isFinite()&&track.trim in 0.125f..32f)
            require(!faderHeadroom||track.gain<=com.musicstudiopro.portable.VolumeFader.linear(com.musicstudiopro.portable.VolumeFader.MAX_GAIN))
            require(faderHeadroom||track.trim==1f)
            add(if(faderHeadroom)"${track.gain}:${track.pan}:${track.trim}:${track.gainUnits}" else "${track.gain}:${track.pan}")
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
        val checksum = File(cache,"$key.wav.sha256")
        if (AlignedWav.valid(output,rate,frames) && checksum.isFile && checksum.length()==64L &&
            checksum.readText().matches(Regex("[0-9a-f]{64}")) && sha256(output,cancelled)==checksum.readText()) {
            progress(1.0)
            return output
        }
        if (output.exists()) check(output.delete())
        if (checksum.exists()) check(checksum.delete())
        check(cache.usableSpace >= 44 + frames * 4 + 16L*1024*1024) { "Insufficient space for mix" }
        PcmMixRenderer.render(tracks, output, rate, frames, cancelled, progress,faderHeadroom=faderHeadroom)
        check(AlignedWav.valid(output,rate,frames)) { "Invalid rendered WAV" }
        val hash=sha256(output,cancelled)
        val temp=File.createTempFile("mix-",".part",cache)
        try {
            temp.writeText(hash)
            check(temp.renameTo(checksum)) { "Cannot publish mix checksum" }
        } finally { temp.delete() }
        return output
    }
    companion object {
        fun sha256(file: File,cancelled: () -> Boolean = {false}): String {
            val md=MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buffer=ByteArray(65536)
                while(true) {
                    if(cancelled())throw java.util.concurrent.CancellationException()
                    val n=input.read(buffer);if(n<0)break
                    md.update(buffer,0,n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }
    }
}
