package com.musicstudiopro

import android.content.Context
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import java.io.FilterInputStream
import java.io.InputStream

/** Only model downloads; no audio or user files are transmitted. */
object ModelDownloadCatalog {
    data class Entry(val id:String,val title:String,val url:String,val sha:String,val limit:Long)
    val entries=listOf(
        Entry("six","HTDemucs6",ModelManager.URL,ModelManager.SHA,300_000_000L),
        Entry("drum","DrumSep",DrumSepEngine.URL,DrumSepEngine.SHA,168050967L)
    )
    fun install(context:Context,entry:Entry,cancelled:()->Boolean,progress:(Long,Long)->Unit){
        require(entry in entries)
        var url=URL(entry.url)
        var connection:HttpsURLConnection?=null
        try{
            for(attempt in 0..5){
                require(url.protocol=="https" && url.userInfo==null)
                check(!cancelled())
                val c=url.openConnection() as HttpsURLConnection
                connection=c
                c.instanceFollowRedirects=false
                c.connectTimeout=30000;c.readTimeout=60000
                c.requestMethod="GET"
                c.setRequestProperty("Accept-Encoding","identity")
                val code=c.responseCode
                if(code in listOf(301,302,303,307,308)){
                    val next=c.getHeaderField("Location") ?: error("Missing redirect")
                    url=URL(url,next);c.disconnect();continue
                }
                require(code==200){"Download HTTP $code"}
                val length=c.contentLengthLong
                require(length<=entry.limit)
                val manager=ModelManager(context)
                c.inputStream.use{raw->
                    val stream=object:FilterInputStream(raw){
                        var total=0L
                        fun report(n:Int){if(n>0){total+=n;require(total<=entry.limit);progress(total,length)}}
                        override fun read(b:ByteArray,off:Int,len:Int):Int{
                            check(!cancelled()){"Download cancelled"}
                            return super.read(b,off,len).also{report(it)}
                        }
                        override fun read():Int{
                            check(!cancelled()){"Download cancelled"}
                            return super.read().also{if(it>=0)report(1)}
                        }
                    }
                    if(entry.id=="six")manager.install(stream) else manager.installDrum(stream)
                }
                return
            }
            error("Too many redirects")
        }finally{connection?.disconnect()}
    }
}
