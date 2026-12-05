package com.musicstudiopro.bollywood

import com.musicstudiopro.replacement.ReplacementSoundFontPolicy
import com.musicstudiopro.soundpacks.SoundFontPresets
import com.musicstudiopro.soundpacks.IndianSoundCatalog
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/** Optional additive sound library, independent of standard replacement. */
object BollywoodSoundCatalog {
    data class Entry(val file: File, val preset: SoundFontPresets.Preset) {
        val kind get() = IndianSoundCatalog.playbackKind(preset.name, preset.bank)
        val bpmHint get() = IndianSoundCatalog.bpmHint(preset.name)
    }
    fun verified(file: File, cancelled: () -> Boolean = { false }): Boolean {
        if (!file.isFile || file.length() != ReplacementSoundFontPolicy.RESERVED_SIZE) return false
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                if (cancelled()) throw CancellationException()
                val n = input.read(buffer)
                if (n < 0) break
                md.update(buffer, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) } ==
            ReplacementSoundFontPolicy.RESERVED_SHA256
    }
    fun discover(files: List<File>, cancelled: () -> Boolean = { false }): List<Entry> {
        for (file in files.distinctBy { it.absolutePath }) {
            if (cancelled()) throw CancellationException()
            val valid = try { verified(file, cancelled) }
                catch (e: java.io.IOException) { false }
                catch (e: SecurityException) { false }
            if (valid) return SoundFontPresets.read(file).map { Entry(file, it) }
        }
        return emptyList()
    }
}
