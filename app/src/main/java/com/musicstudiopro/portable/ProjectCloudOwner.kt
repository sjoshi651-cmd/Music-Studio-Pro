package com.musicstudiopro.portable
import java.io.File
import java.nio.file.Files

/** A local-only owner binding. No email, token or Drive ID in portable manifests.
 * Binding remains after failure so retry cannot silently switch accounts. */
internal object ProjectCloudOwner {
    private fun valid(s:String)=s.matches(Regex("[A-Za-z0-9_-]{1,255}"))
    @Synchronized fun bind(directory:File,subject:String){
        require(valid(subject) && directory.isDirectory && directory.canonicalFile==directory.absoluteFile)
        val owner=File(directory,"cloud-owner")
        require(!Files.isSymbolicLink(owner.toPath())){"Unsafe project account binding"}
        if(owner.exists()){
            require(owner.isFile && owner.length() in 1L..255L && owner.readText()==subject){"Project belongs to a different Google account"}
            return
        }
        val tmp=File.createTempFile(".cloud-owner-",".part",directory)
        try{
            java.io.FileOutputStream(tmp).use{it.write(subject.toByteArray(Charsets.UTF_8));it.fd.sync()}
            try{Files.move(tmp.toPath(),owner.toPath())}catch(e:java.nio.file.FileAlreadyExistsException){
                require(owner.isFile && !Files.isSymbolicLink(owner.toPath()) && owner.length() in 1L..255L && owner.readText()==subject){"Project belongs to a different Google account"}
            }
        }finally{tmp.delete()}
    }
}
