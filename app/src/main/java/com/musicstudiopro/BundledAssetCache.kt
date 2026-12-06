package com.musicstudiopro

import android.content.Context
import java.io.File
import java.security.MessageDigest

/** Verify packaged asset identity and repair private cache copies without trusting stale filenames. */
object BundledAssetCache {
    private fun digest(input: java.io.InputStream, cancelled: () -> Boolean): String {
        val md=MessageDigest.getInstance("SHA-256")
        val buffer=ByteArray(65536)
        while(true) {
            if(cancelled()) throw java.util.concurrent.CancellationException()
            val n=input.read(buffer)
            if(n<0)break
            md.update(buffer,0,n)
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    @Synchronized fun get(context: Context, asset: String, target: File,
                         cancelled: () -> Boolean = {false}): File {
        require(asset.startsWith("models/") || asset.startsWith("soundfonts/"))
        val manifest = runCatching { context.assets.open("asset-sha256.json").bufferedReader().use { org.json.JSONObject(it.readText()) } }.getOrNull()
        val expected = manifest?.optString(asset)?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
            ?: context.assets.open(asset).use { digest(it,cancelled) }
        if(target.isFile && target.inputStream().buffered().use { digest(it,cancelled) }==expected) return target
        val parent=requireNotNull(target.absoluteFile.parentFile)
        check(parent.isDirectory || parent.mkdirs())
        val tmp=File.createTempFile("asset-copy-",".part",parent)
        try {
            context.assets.open(asset).use { input ->
                tmp.outputStream().buffered().use { out ->
                    val buffer=ByteArray(65536)
                    while(true) {
                        if(cancelled())throw java.util.concurrent.CancellationException()
                        val n=input.read(buffer);if(n<0)break
                        require(parent.usableSpace>=n.toLong()) { "Insufficient asset cache storage" }
                        out.write(buffer,0,n)
                    }
                }
            }
            require(tmp.inputStream().buffered().use { digest(it,cancelled) }==expected) { "Packaged asset checksum mismatch" }
            if(cancelled())throw java.util.concurrent.CancellationException()
            java.nio.file.Files.move(tmp.toPath(),target.toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            return target
        } finally { tmp.delete() }
    }
}
