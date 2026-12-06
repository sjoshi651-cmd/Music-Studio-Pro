package com.musicstudiopro

import android.content.Context
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import java.io.File
import android.os.Environment

/** Only model downloads; no audio or user files are transmitted. */
object ModelDownloadCatalog {
    data class Entry(val id:String,val title:String,val url:String,val sha:String,val limit:Long)
    val entries=listOf(
        Entry("six","HTDemucs6",ModelManager.URL,ModelManager.SHA,300_000_000L),
        Entry("drum","DrumSep",DrumSepEngine.URL,DrumSepEngine.SHA,168050967L)
    )
    class Paused:java.io.IOException("Download paused; partial file retained")
    @Synchronized fun install(context:Context,entry:Entry,cancelled:()->Boolean,progress:(Long,Long)->Unit){
        require(entry in entries)
        val manager=ModelManager(context)
        val existing=if(entry.id=="six")manager.installed else manager.drumInstalled
        if(existing.isFile && runCatching { ModelManager.verifyDigest(existing,entry.sha) }.isSuccess)return
        val base=if(RoformerModelStore(context).preferSd())
            context.getExternalFilesDirs(null).filterNotNull().firstOrNull {
                Environment.isExternalStorageRemovable(it) && Environment.getExternalStorageState(it)==Environment.MEDIA_MOUNTED
            } ?: error("Selected SD card unavailable") else context.filesDir
        val dir=File(base,"model-downloads")
        check(dir.isDirectory || dir.mkdirs())
        val part=File(dir,entry.id+"-"+entry.sha+".part")
        require(part.length()<=entry.limit)
        fun checkPause(){if(cancelled())throw Paused()}
        var url=URL(entry.url)
        var connection:HttpsURLConnection?=null
        try{
            for(attempt in 0..5){
                checkPause()
                require(url.protocol=="https" && url.userInfo==null)
                val offset=part.length()
                val c=url.openConnection() as HttpsURLConnection
                connection=c
                c.instanceFollowRedirects=false
                c.connectTimeout=30000;c.readTimeout=15000
                c.setRequestProperty("Accept-Encoding","identity")
                if(offset>0)c.setRequestProperty("Range","bytes="+offset+"-")
                val code=c.responseCode
                if(code in listOf(301,302,303,307,308)){
                    url=URL(url,c.getHeaderField("Location") ?: error("Missing redirect"))
                    c.disconnect();continue
                }
                var total:Long
                var start:Long
                if(code==206){
                    val match=Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)").matchEntire(c.getHeaderField("Content-Range").orEmpty()) ?: error("Invalid range")
                    start=match.groupValues[1].toLong()
                    total=match.groupValues[3].toLong()
                    require(start==offset && match.groupValues[2].toLong()==total-1)
                }else if(code==200){
                    start=0;total=c.contentLengthLong
                }else if(code==416 && offset>0){
                    total=offset;start=offset
                    require(c.getHeaderField("Content-Range")=="bytes */"+offset)
                }else error("Download HTTP "+code)
                require(total in 1..entry.limit && start<=total)
                require(dir.usableSpace>=total-start) {"Insufficient download storage"}
                var done=start
                progress(done,total)
                if(code!=416){
                    c.inputStream.use{input->
                        java.io.FileOutputStream(part,start>0).use{out->
                            val b=ByteArray(65536)
                            while(true){
                                checkPause()
                                val n=input.read(b);if(n<0)break
                                require(done+n<=total)
                                out.write(b,0,n);done+=n;progress(done,total)
                            }
                        }
                    }
                }
                require(part.length()==total) {"Incomplete download; resume to retry"}
                checkPause()
                try{ModelManager.verifyDigest(part,entry.sha)}catch(e:IllegalArgumentException){part.delete();throw e}
                checkPause()
                part.inputStream().use{if(entry.id=="six")manager.install(it) else manager.installDrum(it)}
                part.delete()
                return
            }
            error("Too many redirects")
        }finally{connection?.disconnect()}
    }
}
