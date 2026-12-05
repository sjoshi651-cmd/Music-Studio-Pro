package com.musicstudiopro.replacement

import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/** Reusable PCM renders; cache eviction by Android is safe. */
class SynthesisCheckpoint(private val directory: File) {
    fun render(synthesis: InstrumentSynthesis, choice: InstrumentSynthesis.Choice,
               midi: File, frames: Long, cancelled: () -> Boolean): File = synchronized(lock) {
        require(frames in 1..1073741814L)
        fun checkCancel() { if (cancelled()) throw CancellationException() }
        fun digest(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    checkCancel()
                    val n = input.read(buffer)
                    if (n < 0) break
                    md.update(buffer, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }
        fun key(): String {
            val soundFontDigest = digest(choice.soundFont)
            ReplacementSoundFontPolicy.requireAllowed(choice.soundFont, cancelled, soundFontDigest)
            val identity = "pcm-v1:44100:2:16:$frames:${choice.preset.bank}:${choice.preset.program}:${digest(midi)}:${soundFontDigest}"
            return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 255) }
        }
        checkCancel()
        check(directory.isDirectory || directory.mkdirs())
        val identity = key()
        val target = File(directory, "$identity.pcm")
        if (target.isFile && target.length() == frames*4) {
            target.setLastModified(System.currentTimeMillis())
            return@synchronized target
        }
        check(!target.exists() || target.delete())
        try {
            synthesis.render(choice, midi, target, frames, cancelled)
            checkCancel()
            check(key() == identity) { "Synthesis input changed during render" }
            check(target.length() == frames*4)
            target
        } catch (e: Throwable) {
            target.delete()
            throw e
        }
    }
    /** Run only while holding the shared mix lock, before acquiring any PCM inputs. */
    fun prune(maxBytes: Long = 512L * 1024 * 1024) = synchronized(lock) {
        require(maxBytes >= 0)
        val entries = directory.listFiles().orEmpty().filter {
            it.isFile && it.name.matches(Regex("[0-9a-f]{64}\\.pcm"))
        }.sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
        var total = entries.sumOf { it.length() }
        for (entry in entries) {
            if (total <= maxBytes && directory.usableSpace >= 128L * 1024 * 1024) break
            val bytes = entry.length()
            if (entry.delete()) total -= bytes
        }
    }
    companion object {
        private val lock = Any()
        internal val mixLock = Any()
    }
}
