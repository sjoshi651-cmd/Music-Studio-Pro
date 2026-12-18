package com.musicstudiopro.portable

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/** Android can expose an app-private directory through /data/user/0 and
 * /data/data aliases. Resolve the existing parent, never a linked destination.
 * This does not allow overwrite or a symlink that redirects a project file. */
internal object PortableStoragePath {
    fun newDestination(requested:File):File {
        val absolute=requested.absoluteFile
        require(absolute.name.isNotEmpty() && absolute.name !in setOf(".","..")){"Invalid project destination name"}
        val parent=absolute.parentFile?.canonicalFile ?: error("Project destination has no parent")
        require(parent.isDirectory){"Project destination folder is missing"}
        val destination=File(parent,absolute.name)
        require(!Files.exists(destination.toPath(),LinkOption.NOFOLLOW_LINKS) &&
            !Files.isSymbolicLink(destination.toPath()) && destination.canonicalFile==destination.absoluteFile){
            "Project destination already exists or is unsafe"
        }
        return destination
    }
}
