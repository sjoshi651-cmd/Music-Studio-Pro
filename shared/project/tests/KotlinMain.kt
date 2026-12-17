import com.musicstudiopro.portable.PortableProjectManifest
import java.io.File
fun main(args:Array<String>){
    try{
        if(args[0]=="migration"){testMigration(File(args[1]));return}
        val m=PortableProjectManifest.decode(File(args[0]).readBytes())
        if(args.size>2 && args[2]=="verify")m.verifyAssets(File(args[3]))
        if(args.size>1)File(args[1]).writeText(m.json)
        println("KOTLIN_PORTABLE_PROJECT PASS")
    }catch(e:Exception){System.err.println("REJECT: "+e.message);kotlin.system.exitProcess(1)}
}
