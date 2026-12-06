package com.musicstudiopro.soundpacks

import android.content.Context
import java.io.File
import java.security.MessageDigest

/** Permanent identity pin for the supplied SSCANINDIA bank, plus locally learned
 * identities for other explicitly named reserved banks. Byte-identical copies
 * remain excluded after renaming or clearing application preferences.
 */
class ReservedSoundFonts(context: Context) {
    private val prefs=context.getSharedPreferences("reserved-soundfont-identities",Context.MODE_PRIVATE)
    private fun known()=prefs.getStringSet("sha256",emptySet()).orEmpty()
        .filter { it.matches(Regex("[0-9a-f]{64}")) }.toSet()
    fun rememberNamed(name: String, sha256: String) {
        require(SoundFontPresets.isReservedName(name) && sha256.matches(Regex("[0-9a-f]{64}")))
        synchronized(lock) {
            check(prefs.edit().putStringSet("sha256",known()+sha256).commit()) { "Cannot store reserved SoundFont identity" }
        }
    }
    fun digest(file: File, cancelled: () -> Boolean = {false}): String {
        require(file.isFile && file.length() in 12L..SoundPackManager.MAX_BYTES)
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
    fun allows(file: File, cancelled: () -> Boolean = {false}): Boolean {
        if(!SoundFontPresets.allowedForStandardReplacement(file)) return false
        val hashes=known()
        // Size is only a fast path for the pinned identity, never an identity by itself.
        if (file.length() != SSCANINDIA_BYTES && hashes.isEmpty()) return true
        return !isReservedDigest(digest(file,cancelled),hashes)
    }
    companion object {
        private val lock=Any()
        // Google Drive metadata for the original supplied by the project owner.
        const val SSCANINDIA_SHA256 = "50297f0182d4b67f27069ef477986b4fbc9c35a44ed4a358216512ff7e96d42d"
        const val SSCANINDIA_BYTES = 256616602L
        fun isReservedDigest(sha256: String, learned: Set<String> = emptySet()): Boolean =
            sha256.equals(SSCANINDIA_SHA256,true) || sha256.lowercase(java.util.Locale.ROOT) in learned
    }
}
