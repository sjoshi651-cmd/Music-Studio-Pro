package com.musicstudiopro.sfz

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipInputStream

/** Separate managed storage: SFZ packages must preserve their relative sample
 * hierarchy. No changes to the existing SF2/portable-project registry. */
internal class SfzPackStore(private val context:Context) {
    private val root=File(context.filesDir,"sfz-packs-v1")
    data class Preset(val pack:File,val file:File) {
        private val label get()=pack.name.replace(Regex("-[0-9a-f]{8}$"),"")
        val style get():String {
            val id=label.lowercase(java.util.Locale.ROOT)
            return when {
                "drskit" in id || "drs kit" in id || "studio" in id -> "Studio Acoustic"
                "muldjord" in id || "rock" in id -> "Rock"
                "virtuosity" in id || "jazz" in id -> "Jazz"
                "nakeddrum" in id || "naked drum" in id || "pop" in id -> "Pop"
                "gogodze" in id || "vintage" in id -> "Vintage"
                "synthesizerpercussion" in id || "electronic" in id || "edm" in id -> "Electronic / EDM"
                else -> "Other SFZ"
            }
        }
        val name get()=style+" — "+label+" / "+file.relativeTo(pack).invariantSeparatorsPath
    }
    fun installed():List<Preset> = root.listFiles().orEmpty().filter{it.isDirectory && !it.name.startsWith(".")}.flatMap{pack->
        pack.walkTopDown().maxDepth(24).filter{it.isFile && it.extension.equals("sfz",true) &&
            it.canonicalPath.startsWith(pack.canonicalPath+File.separator) &&
            it.relativeTo(pack).parentFile?.path.orEmpty().split(File.separator).none{part->part.equals("mappings",true)||part.equals("includes",true)}}
            .map{Preset(pack,it)}.toList()
    }.sortedBy{it.name.lowercase(java.util.Locale.ROOT)}

    private class Copy(private val stage:File,private val cancelled:()->Boolean) {
        private var bytes=0L;private var count=0
        fun checkCancel(){if(cancelled())throw java.util.concurrent.CancellationException()}
        fun target(path:String):File {
            val parts=path.replace('\\','/').trimEnd('/').split('/')
            require(parts.size in 1..24 && parts.all {it.isNotEmpty() && it!="." && it!=".." &&
                it.length<=240 && it.none{c->c.isISOControl()||c==':'}}) {"Unsafe package path"}
            require(++count<=40000) {"Too many package entries"}
            return File(stage,parts.joinToString(File.separator)).canonicalFile.also {
                require(it.path.startsWith(stage.canonicalPath+File.separator))
            }
        }
        fun copy(path:String,input:InputStream) {
            checkCancel()
            val file=target(path)
            require(!file.exists()) {"Duplicate package file: $path"}
            check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
            val buffer=ByteArray(65536)
            file.outputStream().buffered().use { out ->
                var local=0L
                while(true){
                    checkCancel()
                    val n=input.read(buffer);if(n<0)break
                    local+=n;bytes+=n
                    require(local<=2L*1024*1024*1024 && bytes<=8L*1024*1024*1024) {"SFZ package exceeds import limit"}
                    check(stage.usableSpace>=n+32L*1024*1024) {"Insufficient SFZ storage"}
                    out.write(buffer,0,n)
                }
            }
        }
    }
    private fun install(label:String,cancelled:()->Boolean,fill:(Copy)->Unit):Int {
        val name=label.trim().take(80)
        require(name.isNotEmpty() && !name.startsWith(".") && name.none{it.isISOControl()||it in "/\\:"}) {"Invalid kit name"}
        check(root.isDirectory || root.mkdirs())
        val stage=java.nio.file.Files.createTempDirectory(root.toPath(),".import-").toFile()
        try {
            fill(Copy(stage,cancelled))
            val definitions=stage.walkTopDown().filter{it.isFile && it.extension.equals("sfz",true)}.toList()
            require(definitions.isNotEmpty()) {"No SFZ definitions found. Select the whole extracted kit with samples."}
            require(definitions.all{it.length() in 1..4L*1024*1024}) {"Invalid SFZ definition size"}
            if(cancelled())throw java.util.concurrent.CancellationException()
            val target=File(root,name+"-"+UUID.randomUUID().toString().take(8))
            java.nio.file.Files.move(stage.toPath(),target.toPath())
            return definitions.count{it.name.endsWith(".sfz",true)}
        }finally{stage.deleteRecursively()}
    }

    fun importZip(input:InputStream,label:String,cancelled:()->Boolean={false})=install(label,cancelled){copy->
        ZipInputStream(input.buffered()).use { zip ->
            while(true){
                copy.checkCancel()
                val entry=zip.nextEntry?:break
                if(entry.isDirectory){ val dir=copy.target(entry.name);check(dir.isDirectory || dir.mkdirs()) }
                else copy.copy(entry.name,zip)
                zip.closeEntry()
            }
        }
    }

    fun importFolder(tree:Uri,label:String,cancelled:()->Boolean={false})=install(label,cancelled){copy->
        val seen=HashSet<String>()
        fun walk(id:String,prefix:String,depth:Int){
            copy.checkCancel()
            require(depth<=24 && seen.add(id)) {"Invalid folder recursion"}
            val columns=arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE)
            val children=DocumentsContract.buildChildDocumentsUriUsingTree(tree,id)
            val cursor=context.contentResolver.query(children,columns,null,null,null)?:error("Cannot read SFZ folder")
            val entries=cursor.use{c->
                val list=ArrayList<Triple<String,String,String>>()
                while(c.moveToNext()){require(list.size<40000);list.add(Triple(c.getString(0),c.getString(1),c.getString(2)))}
                list
            }
            for((child,name,mime) in entries){
                copy.checkCancel()
                require(name.isNotBlank() && !name.contains('/') && !name.contains('\\')) {"Unsafe document name"}
                val path=prefix+name
                if(mime==DocumentsContract.Document.MIME_TYPE_DIR){val dir=copy.target(path);check(dir.isDirectory||dir.mkdirs());walk(child,path+"/",depth+1)}
                else {
                    val uri=DocumentsContract.buildDocumentUriUsingTree(tree,child)
                    context.contentResolver.openInputStream(uri)?.use{copy.copy(path,it)}?:error("Cannot read $name")
                }
            }
        }
        walk(DocumentsContract.getTreeDocumentId(tree),"",0)
    }

    /** Check the paths before any native parsing. Unsupported dynamic path
     * macros fail closed rather than reading outside the managed kit. */
    fun validate(preset:Preset):File {
        val pack=preset.pack.canonicalFile
        require(pack.parentFile==root.canonicalFile && preset.file.canonicalPath.startsWith(pack.path+File.separator))
        val main=preset.file.canonicalFile
        require(main.isFile && main.extension.equals("sfz",true))
        val visited=HashSet<File>();var defaultPath=""
        val includes=Regex("""(?i)^\s*#include\s+"([^"]+)"\s*$""")
        val opcodes=Regex("""(?i)(?:^|\s|>)(sample|default_path)\s*=\s*(.*?)(?=\s+[a-zA-Z0-9_]+\s*=|\s*<|$)""")
        fun path(value:String):String {
            val v=value.trim().trim('"').replace('\\','/')
            require(v.isNotEmpty() && !v.startsWith("/") && ':' !in v && '$' !in v && v.none{it.isISOControl()}) {"Unsupported SFZ path: $value"}
            return v
        }
        fun inside(base:File,value:String):File=File(base,value).canonicalFile.also{
            require(it==pack || it.path.startsWith(pack.path+File.separator)) {"SFZ reference escapes its package"}
        }
        fun verify(file:File,depth:Int){
            require(depth<=16 && file.isFile && file.length() in 1..4L*1024*1024) {"Missing or oversized SFZ include: "+file.name}
            if(!visited.add(file))return
            require(visited.size<=1000) {"Too many SFZ includes"}
            file.useLines { lines ->
                for(raw in lines){
                    val line=raw.substringBefore("//").trim()
                    require('$' !in line && !line.startsWith("#define",true)) {"SFZ path macros require compatibility validation before use"}
                    require(!line.contains("#include",true)||line.startsWith("#include",true)) {"SFZ include must be on its own line"}
                    if(line.startsWith("#include",true)){
                        val name=path(includes.matchEntire(line)?.groupValues?.get(1)?:error("Unsupported SFZ include"))
                        // sfizz uses root-SFZ relative include paths.
                        verify(inside(main.parentFile!!,name),depth+1)
                    }
                    for(match in opcodes.findAll(line)){
                        val kind=match.groupValues[1].lowercase(java.util.Locale.ROOT)
                        val rawValue=match.groupValues[2].trim()
                        if(kind=="sample" && rawValue.startsWith("*"))continue
                        val value=path(rawValue)
                        if(kind=="default_path"){
                            inside(main.parentFile!!,value)
                            defaultPath=value
                        }else{
                            val base=if(defaultPath.isBlank())main.parentFile!! else inside(main.parentFile!!,defaultPath)
                            val sample=inside(base,value)
                            require(sample.isFile) {"Missing SFZ sample: $value"}
                        }
                    }
                }
            }
        }
        verify(main,0)
        return main
    }
}
