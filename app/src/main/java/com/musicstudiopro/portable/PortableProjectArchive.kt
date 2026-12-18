package com.musicstudiopro.portable

import java.io.*
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/** MSPROJ1: 8 magic bytes, uint32 BE manifest length, JSON, then blobs in
 * SHA-256 lexical order. No arbitrary archive paths or compression. */
object PortableProjectArchive {
    private val magic="MSPROJ1\n".toByteArray(Charsets.US_ASCII)
    private const val maxManifest=4*1024*1024
    private const val maxTotal=64L*1024*1024*1024
    private fun checkCancel(cancelled:()->Boolean){if(cancelled())throw CancellationException()}
    private fun copyExact(input:InputStream,output:OutputStream,count:Long,digest:String,cancelled:()->Boolean){
        val md=MessageDigest.getInstance("SHA-256")
        val buffer=ByteArray(1024*1024);var left=count
        while(left>0){
            checkCancel(cancelled)
            val n=input.read(buffer,0,minOf(left,buffer.size.toLong()).toInt())
            require(n>0){"Truncated project archive"}
            md.update(buffer,0,n);output.write(buffer,0,n);left-=n
        }
        require(md.digest().joinToString(""){"%02x".format(it.toInt() and 255)}==digest){"Asset checksum mismatch"}
    }
    private fun total(m:PortableProjectManifest):Long{
        var size=0L
        for(n in m.assets.values){require(n<=maxTotal-size){"Project exceeds archive limit"};size+=n}
        return size
    }
    fun write(directory:File,destination:File,cancelled:()->Boolean={false}){
        val root=directory.canonicalFile
        val dest=PortableStoragePath.newDestination(destination)
        require(dest.extension.equals("msproject",true)){"Choose an .msproject filename"}
        require(!dest.path.startsWith(root.path+File.separator)){"Export destination must be outside the source project"}
        val manifestFile=File(root,"manifest.json")
        require(manifestFile.canonicalFile==manifestFile && manifestFile.isFile && manifestFile.length() in 1L..maxManifest.toLong())
        val data=manifestFile.readBytes();val manifest=PortableProjectManifest.decode(data)
        val length=total(manifest)
        require(dest.parentFile.usableSpace>=length+data.size+12L){"Not enough free storage to export this project"}
        val temp=File.createTempFile(".msproject-",".part",dest.parentFile)
        try{
            FileOutputStream(temp).use{raw->
                val out=DataOutputStream(BufferedOutputStream(raw))
                out.write(magic);out.writeInt(data.size);out.write(data)
                for((digest,bytes) in manifest.assets.toSortedMap()){
                    val file=File(root,PortableProjectManifest.assetRelativePath(digest))
                    require(file.canonicalFile==file && file.isFile && file.length()==bytes){"Invalid asset path or length"}
                    file.inputStream().buffered().use{input->copyExact(input,out,bytes,digest,cancelled);require(input.read()==-1){"Asset changed"}}
                }
                out.flush();raw.fd.sync()
            }
            checkCancel(cancelled)
            require(temp.length()==length+data.size+12L)
            PortableStoragePath.newDestination(dest)
            Files.move(temp.toPath(),dest.toPath())
        }finally{temp.delete()}
    }
    fun read(source:File,destination:File,cancelled:()->Boolean={false}):PortableProjectManifest{
        require(source.isFile && !Files.isSymbolicLink(source.toPath())){"Missing or unsafe project archive"}
        val dest=PortableStoragePath.newDestination(destination)
        val stage=Files.createTempDirectory(dest.parentFile.toPath(),".msproject-import-").toFile()
        try{
            val result=DataInputStream(source.inputStream().buffered()).use{input->
                val header=ByteArray(magic.size);input.readFully(header);require(header.contentEquals(magic)){"Unsupported project archive"}
                val n=input.readInt();require(n in 1..maxManifest)
                val data=ByteArray(n);input.readFully(data);val m=PortableProjectManifest.decode(data)
                val size=total(m)
                require(source.length()==12L+n+size && stage.usableSpace>=size+n){"Archive length or disk space"}
                check(File(stage,"blobs").mkdir())
                for((digest,bytes) in m.assets.toSortedMap()){
                    val file=File(stage,PortableProjectManifest.assetRelativePath(digest))
                    FileOutputStream(file).use{out->copyExact(input,out,bytes,digest,cancelled);out.fd.sync()}
                }
                require(input.read()==-1){"Unexpected trailing archive bytes"}
                checkCancel(cancelled)
                FileOutputStream(File(stage,"manifest.json")).use{it.write(data);it.fd.sync()}
                m
            }
            checkCancel(cancelled)
            PortableStoragePath.newDestination(dest)
            Files.move(stage.toPath(),dest.toPath())
            return result
        }finally{stage.deleteRecursively()}
    }
}
