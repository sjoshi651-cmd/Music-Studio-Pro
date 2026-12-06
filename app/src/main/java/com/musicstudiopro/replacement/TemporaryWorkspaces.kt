package com.musicstudiopro.replacement

import java.io.File
import java.nio.file.Files

/** Startup-only, narrowly scoped cleanup of abandoned render scratch data.
 * Never traverses the permanent stems, MIDI, checkpoint or model directories.
 */
object TemporaryWorkspaces {
    private const val MAX_AGE_MS = 24L * 60 * 60 * 1000
    private val workName = Regex("(group-pcm|replacement-work)-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val partName = Regex("mix-[0-9]+\\.part")
    private var started = false

    @Synchronized
    fun cleanupAtProcessStartup(cache: File): Int {
        if (started) return 0
        started = true
        return cleanup(cache, System.currentTimeMillis())
    }

    internal fun cleanup(cache: File, now: Long): Int {
        if (!cache.isDirectory) return 0
        var removed = 0
        val root = cache.canonicalFile
        fun old(file: File): Boolean {
            val modified = file.lastModified()
            return modified > 0 && modified <= now - MAX_AGE_MS
        }
        fun directChild(file: File, parent: File): Boolean =
            !Files.isSymbolicLink(file.toPath()) && file.canonicalFile.parentFile == parent.canonicalFile

        // Avoid following symlinks anywhere in a scratch tree.
        fun deleteTree(file: File): Boolean {
            if (Files.isSymbolicLink(file.toPath())) return false
            if (file.isDirectory) {
                val children = file.listFiles() ?: return false
                for (child in children) {
                    if (!directChild(child,file) || !deleteTree(child)) return false
                }
            }
            return file.delete()
        }
        for (file in root.listFiles().orEmpty()) {
            if (file.isDirectory && workName.matches(file.name) && old(file) && directChild(file,root)) {
                if (deleteTree(file)) removed++
            }
        }
        for (name in listOf("replacement-full-mixes","stem-group-mixes")) {
            val dir = File(root,name)
            if (!dir.isDirectory || !directChild(dir,root)) continue
            for (file in dir.listFiles().orEmpty()) {
                if (file.isFile && partName.matches(file.name) && old(file) && directChild(file,dir)) {
                    if (file.delete()) removed++
                }
            }
        }
        return removed
    }
}
