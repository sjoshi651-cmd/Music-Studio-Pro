package com.musicstudiopro.replacement

import java.io.File

object OrphanPreviewCleanup {
    private var started = false
    @Synchronized fun once(cache: File, pending: File?) {
        if (started) return
        started = true
        sweep(cache, pending, System.currentTimeMillis())
    }
    internal fun sweep(cache: File, pending: File?, now: Long) {
        val uuid = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
        val work = Regex("(replacement-work|preview-midi|bollywood)-$uuid")
        val preview = Regex("preview-[0-9]+\\.wav")
        val root = cache.canonicalFile
        for (entry in root.listFiles().orEmpty()) {
            if (entry == pending?.canonicalFile || entry.canonicalFile != entry.absoluteFile) continue
            if (entry.lastModified() <= 0 || now-entry.lastModified() < 24L*60*60*1000) continue
            if (entry.isFile && preview.matches(entry.name)) entry.delete()
            else if (entry.isDirectory && work.matches(entry.name)) {
                // Only direct generated files; never follow symlinks or nested directories.
                val children = entry.listFiles() ?: continue
                if (children.all { it.isFile && it.canonicalFile == it.absoluteFile &&
                    it.name.matches(Regex(if (entry.name.startsWith("bollywood-")) "(mix\\.f32|tempo\\.f32|mix\\.wav|note\\.mid|note\\.pcm)" else "(track-[0-9]+\\.pcm|drum-[0-9]+\\.mid|midi-[0-9]+\\.part)")) }) {
                    children.forEach { it.delete() }
                    entry.delete()
                }
            }
        }
    }
}
