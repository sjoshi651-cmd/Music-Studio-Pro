package com.musicstudiopro.replacement

import android.content.ContentResolver
import android.net.Uri
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/** Copy a newly created SAF document, then verify its actual bytes before reporting success. */
object VerifiedWavExport {
    internal data class Fingerprint(val bytes: Long, val sha256: List<Byte>)

    internal fun transfer(input: InputStream, output: OutputStream? = null): Fingerprint {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (n == 0) throw IOException("Audio stream stopped making progress")
            output?.write(buffer,0,n)
            digest.update(buffer,0,n)
            total += n
        }
        return Fingerprint(total,digest.digest().toList())
    }

    fun copy(resolver: ContentResolver, source: File, destination: Uri) {
        require(destination.scheme == "content") { "Invalid export destination" }
        ExportWavValidation.validate(source)
        val length = source.length()
        val modified = source.lastModified()
        var opened = false
        try {
            val actual = source.inputStream().buffered().use { input ->
                val stream = resolver.openOutputStream(destination,"wt")
                    ?: throw IOException("Cannot open export destination")
                opened = true
                stream.use { out ->
                    transfer(input,out).also { out.flush() }
                }
            }
            check(actual.bytes == length && source.length()==length && source.lastModified()==modified) {
                "Source WAV changed during export"
            }
            val saved = resolver.openInputStream(destination)?.use { transfer(it) }
                ?: throw IOException("Cannot verify saved WAV")
            check(saved == actual) { "Saved WAV did not match the confirmed mix" }
            ExportWavValidation.validate(source)
            val confirmed = source.inputStream().buffered().use { transfer(it) }
            check(confirmed == actual && source.length()==length && source.lastModified()==modified) {
                "Confirmed source changed during export verification"
            }
        } catch (e: Exception) {
            // Do not delete a provider document whose prior existence cannot be established.
            // Best effort truncate only after this export has opened it for writing.
            if (opened) {
                val cleared = runCatching {
                    val out = resolver.openOutputStream(destination,"wt")
                        ?: throw IOException("Cannot clear incomplete export")
                    out.use { it.flush() }
                    resolver.openInputStream(destination)?.use { it.read() == -1 } == true
                }.getOrDefault(false)
                throw IOException((e.message ?: "Export failed") +
                    if (cleared) "; incomplete output cleared. Retry export."
                    else "; destination may contain incomplete audio. Check or delete it before retrying.", e)
            }
            throw e
        }
    }
}
