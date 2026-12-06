package com.musicstudiopro.soundpacks

import android.content.Context
import java.io.File
import java.security.MessageDigest

/** Local identity registry for explicitly named reserved banks.
 * A learned digest excludes future byte-identical copies even after a rename.
 * It is not a substitute for independently verifying the original SSCANINDIA asset.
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
        return hashes.isEmpty() || digest(file,cancelled) !in hashes
    }
    companion object { private val lock=Any() }
}
