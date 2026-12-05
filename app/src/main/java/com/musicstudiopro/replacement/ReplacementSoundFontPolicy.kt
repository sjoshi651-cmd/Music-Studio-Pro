package com.musicstudiopro.replacement

import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CancellationException

object ReplacementSoundFontPolicy {
    const val RESERVED_SIZE = 256616602L
    const val RESERVED_SHA256 = "50297f0182d4b67f27069ef477986b4fbc9c35a44ed4a358216512ff7e96d42d"
    fun reservedName(file: File): Boolean =
        file.name.matches(Regex("(?i)(?:local-)?SSCANINDIA(?:-[0-9]+)?\\.sf2"))
    fun requireAllowed(file: File, cancelled: () -> Boolean = { false }, knownDigest: String? = null) {
        require(file.isFile && !reservedName(file)) { "SoundFont unavailable for standard replacement" }
        if (file.length() != RESERVED_SIZE) return
        val hash = knownDigest ?: run {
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
            md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }
        require(hash != RESERVED_SHA256) { "SSCANINDIA is reserved for Add New Bollywood Sound" }
    }
}
