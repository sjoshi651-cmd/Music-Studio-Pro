package com.musicstudiopro.sfz

import java.io.File
import java.util.concurrent.CancellationException

/** Bounded SFZ preprocessor for installed packs. Includes are relative to
 * the root definition (as in sfizz 1.2.3); ARIA dollar macros use the first
 * known identifier prefix. The native engine receives only the checked,
 * flattened text, never unvalidated directives. Original files stay intact. */
internal object SfzDefinitionCompiler {
    private const val MAX_TEXT=32*1024*1024
    private const val MAX_SOURCE=32L*1024*1024
    private val define=Regex("""#define\s+\$([A-Za-z0-9_]+)\s+(\S+)\s*""")
    private val include=Regex("""\s*#include\s+"([^"\r\n]+)"\s*""")
    private val token=Regex("""<([A-Za-z0-9_]+)>|(?<![^\s>])([A-Za-z0-9_]+)\s*=""")
    private fun idChar(c:Char)=c=='_'||c in 'a'..'z'||c in 'A'..'Z'||c in '0'..'9'
    fun compile(pack:File,main:File,cancelled:()->Boolean={false}):String {
        val root=pack.canonicalFile
        val original=main.canonicalFile
        val base=requireNotNull(original.parentFile)
        fun checkCancel(){if(cancelled())throw CancellationException()}
        fun inside(value:String):File {
            val path=value.replace('\\','/')
            require(path.isNotEmpty()&&!path.startsWith("/")&&':' !in path&&'$' !in path&&path.none{it.isISOControl()}) {"Unsupported SFZ path: "+value.take(160)}
            return File(base,path).canonicalFile.also {
                require(it==root||it.path.startsWith(root.path+File.separator)) {"SFZ reference escapes its package"}
            }
        }
        require(original.path.startsWith(root.path+File.separator))
        val definitions=HashMap<String,String>()
        val active=HashSet<File>()
        val expanded=StringBuilder()
        var reads=0;var inputBytes=0L
        fun expand(raw:String):String {
            var source=raw
            repeat(24){
                if('$' !in source)return source
                val result=StringBuilder();var i=0
                while(i<source.length){
                    val ch=source[i++]
                    if(ch!='$'){result.append(ch);continue}
                    val start=i;var value:String?=null
                    while(i<source.length&&idChar(source[i])&&value==null){
                        i++;value=definitions[source.substring(start,i)]
                    }
                    require(value!=null) {"Undefined SFZ macro: "+source.substring(start,i)}
                    result.append(value)
                    require(result.length<=1024*1024){"Expanded SFZ line is too large"}
                }
                source=result.toString()
            }
            error("Recursive SFZ macro")
        }
        fun visit(file:File,depth:Int){
            checkCancel()
            require(depth<=24&&++reads<=12000&&active.add(file)){"SFZ recursive or excessive includes"}
            try {
                if(!file.isFile) error("Missing SFZ include: ${file.name}")
                val actualBytes=file.length()
                if(actualBytes<=0L) error("Empty SFZ include: ${file.name} (0 bytes)")
                if(actualBytes>MAX_SOURCE) {
                    val actualMiB=actualBytes.toDouble()/(1024.0*1024.0)
                    error("Oversized SFZ include: ${file.name} (${actualBytes} bytes; ${"%.6f".format(java.util.Locale.ROOT,actualMiB)} MiB; limit 32 MiB)")
                }
                inputBytes+=file.length();require(inputBytes<=MAX_TEXT){"SFZ include text exceeds limit"}
                val text=file.readText(Charsets.UTF_8).removePrefix("\uFEFF")
                require('\u0000' !in text){"Invalid SFZ text"}
                // Remove complete block comments first, then line comments.
                val clean=text.replace(Regex("""(?s)/\*.*?\*/""")," ")
                require("/*" !in clean&&"*/" !in clean){"Unsupported SFZ comment"}
                for(raw in clean.lineSequence()){
                    checkCancel()
                    val line=raw.substringBefore("//").trim()
                    if(line.isEmpty())continue
                    if(line.startsWith("#define")){
                        val m=define.matchEntire(line)?:error("Unsupported SFZ macro definition")
                        definitions[m.groupValues[1]]=m.groupValues[2]
                        require(definitions.size<=4096){"Too many SFZ macros"}
                    }else if(line.startsWith("#include")){
                        var pos=0
                        while(pos<line.length){
                            val m=include.matchAt(line,pos)?:error("Unsupported SFZ include directive")
                            visit(inside(expand(m.groupValues[1])),depth+1)
                            pos=m.range.last+1
                        }
                    }else{
                        val out=expand(line)
                        require('#' !in out&&'$' !in out){"Unsupported SFZ directive"}
                        require(expanded.length+out.length+1<=MAX_TEXT){"Expanded SFZ exceeds limit"}
                        expanded.append(out).append('\n')
                    }
                }
            }finally{active.remove(file)}
        }
        visit(original,0)
        val src=expanded.toString()
        val result=StringBuilder()
        var item=token.find(src)?:error("No SFZ opcodes found")
        require(src.substring(0,item.range.first).isBlank()){"Unexpected SFZ text"}
        var header="";var defaultPath="";var regionCount=0;var count=0
        while(true){
            checkCancel()
            require(++count<=2_000_000){"Too many SFZ opcodes"}
            val next=item.next()
            val value=src.substring(item.range.last+1,next?.range?.first?:src.length).trim()
            val tag=item.groupValues[1]
            if(tag.isNotEmpty()){
                require(value.isEmpty()){"Unexpected text after SFZ header"}
                header=tag.lowercase(java.util.Locale.ROOT)
                if(header=="control")defaultPath=""
                if(header=="region")regionCount++
                result.append('<').append(tag).append(">\n")
            }else{
                val name=item.groupValues[2]
                require(value.none{it=='\r'||it=='\n'||it=='<'||it=='>'||it=='#'||it=='$'||it=='\u0000'}) {"Unsupported multiline SFZ opcode: "+name}
                val v=value.replace('\\','/')
                when(name.lowercase(java.util.Locale.ROOT)){
                    "default_path" -> {
                        require(header=="control"){"default_path must appear in a control header"}
                        if(v.isNotBlank())inside(v)
                        defaultPath=v
                    }
                    "sample","image","image_controls" -> {
                        if(!v.startsWith("*")){
                            require(v.isNotBlank()&&!v.startsWith("/")&&':' !in v){"Invalid SFZ sample or image path"}
                            val referenced=inside(defaultPath+v)
                            if(name.equals("sample",true))require(referenced.isFile){"Missing SFZ sample: "+v.take(180)}
                        }
                    }
                }
                result.append(name).append('=').append(value).append('\n')
            }
            require(result.length<=MAX_TEXT){"Compiled SFZ exceeds limit"}
            if(next==null)break
            item=next
        }
        require(regionCount>0){"No SFZ regions found"}
        return result.toString()
    }
}
