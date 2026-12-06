package com.musicstudiopro.replacement

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import java.io.File

/** Only write to a newly created, empty document. Never request truncation. */
object ExportSafety {
    fun openNew(resolver: ContentResolver, destination: Uri, protectedUris: List<Uri>): ParcelFileDescriptor {
        require(destination.scheme == "content") { "Choose a new document" }
        require(protectedUris.none { it == destination || it.normalizeScheme() == destination.normalizeScheme() }) {
            "Original audio is protected"
        }
        val fd = resolver.openFileDescriptor(destination,"rw") ?: error("Cannot open destination")
        try {
            val dst = Os.fstat(fd.fileDescriptor)
            require(android.system.OsConstants.S_ISREG(dst.st_mode) && dst.st_size == 0L) {
                "Export requires a new empty regular document; existing files are protected"
            }
            for (source in protectedUris.distinct()) {
                // The empty-file guard also protects nonempty originals when the provider uses aliases.
                resolver.openFileDescriptor(source,"r")?.use { input ->
                    val src = Os.fstat(input.fileDescriptor)
                    require(src.st_dev != dst.st_dev || src.st_ino != dst.st_ino) {
                        "Destination aliases original audio"
                    }
                }
            }
            return fd
        } catch (t: Throwable) {
            fd.close()
            throw t
        }
    }

    fun recover(cache: File, path: String, bytes: Long, modified: Long): File {
        val root = File(cache,"replacement-full-mixes").canonicalFile
        val file = File(path)
        require(!java.nio.file.Files.isSymbolicLink(file.toPath()))
        require(file.canonicalFile.parentFile == root && file.name.matches(Regex("[0-9a-f]{64}\\.wav")))
        require(file.length()==bytes && file.lastModified()==modified)
        AlignedWav.frames(file)
        return file
    }
}
