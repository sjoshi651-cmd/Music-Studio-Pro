package com.musicstudiopro.replacement

import java.io.File

/** Main-thread ownership transitions; export retains a file until copying finishes. */
object PreviewFileOwnership {
    private val exports = mutableMapOf<File, Int>()
    private val closed = mutableSetOf<File>()
    @Synchronized fun retain(file: File) {
        require(file.isFile)
        exports[file] = (exports[file] ?: 0) + 1
    }
    @Synchronized fun restoreExport(file: File) {
        require(file.isFile)
        if (!exports.containsKey(file)) {
            exports[file] = 1
            closed.add(file)
        }
    }
    @Synchronized fun closePreview(file: File) {
        if (exports.containsKey(file)) closed.add(file) else file.delete()
    }
    @Synchronized fun release(file: File) {
        val count = exports[file] ?: return
        if (count > 1) exports[file] = count - 1
        else {
            exports.remove(file)
            if (closed.remove(file)) file.delete()
        }
    }
}
